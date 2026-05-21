# Feature Implementation Design: 012 — Matching Layer High Availability

> Source: docs/system-design/features/012-matching-ha/
> Status: Design complete (requirements and design reviewed)

---

## Summary

Feature 012 adds warm-standby high availability to the matching layer. Both a primary and a standby matching process tail the same sequencer Chronicle Queue log via `SequencerLogTransport`. The standby maintains a fully up-to-date order book, writes all produced events to its local event log, and routes events to a null SPSC sink (no session-layer delivery) until it acquires the etcd TTL lease. Writing to the event log during standby operation ensures continuity: the standby's event log is a byte-identical replica of the primary's, available to consumers immediately after promotion. On planned handoff (operator-initiated, zero client interruption) or unplanned failover (primary crash), the standby promotes to primary within a bounded window, submits any deferred `TRIGGERED_PENDING` stop commands idempotently, and begins routing events to session layer SPSC queues using pre-established connections.

Split-brain is prevented by an etcd revision-based fencing token checked before every SPSC write and before every synthetic stop submission. The sequencer itself supports active-passive failover using the Chronicle Queue log tail as the authoritative restart position.

No new module dependencies are introduced. All new classes live in `market-matching` (annotation-free) and `market-app` (Spring wiring). No changes to `market-api` interfaces are required beyond what is already defined.

---

## Affected Modules

| Module | Change Type | Summary |
|--------|-------------|---------|
| `market-matching` | Modified classes + new metric constants | `LeaseHolder`, `EtcdLeaseManager`, `InMemoryLeaseManager`, `StopList`, `InstrumentProcessor`, `StandbyLagMonitor` (new); existing metrics classes gain new counter slots |
| `market-sequencer` | Modified class | `SequencerProcessor` adds lease-check-on-write guard (fencing token verification before Chronicle Queue append) |
| `market-app` | Configuration wiring | `TopologyBCConfiguration` wires `EtcdLeaseManager`, `LeaseHolder`, `StandbyLagMonitor`; `MarketProperties` gains `ha` nested record; `MarketConfigValidator` gains HA constraint checks; `SnapshotScheduler` unchanged |

No changes to `market-api`, `market-session`, `market-transport`, `market-rfq`, `market-marketdata`, or `market-audit`.

---

## SBE Wire Format Changes

None. Feature 012 adds no new SBE message types and modifies no existing schemas. All inter-process communication relevant to HA uses existing mechanisms:

- Sequencer command log: `SequencedCommand` frame layout unchanged (8-byte seqNo header + 72-byte command payload)
- Matching event log: `MatchingEvent` SBE schema (templateId=2) unchanged
- etcd lease coordination is via gRPC (jetcd client) — no SBE involvement

---

## New Classes

### `StandbyLagMonitor` (`market-matching`)

**Package:** `com.soliscode.market.matching`

**Responsibility:** Periodically reads the sequencer log tail position and the standby's `lastAppliedSeqNo` from `InstrumentProcessor`. Computes lag, records the metric, and emits a WARN via the async logger if lag exceeds the configured threshold. Runs on the `metrics-reporter` thread (T9) or a dedicated background thread — not on the matching thread.

**Key fields:**

```java
private final SequencerLogTransport sequencerLogTransport;  // for tailSequenceNo()
private final InstrumentProcessor[] processors;             // for lastAppliedSeqNo
private final long lagAlertThreshold;                       // from config
private final int lagAlertCounterSlot;                      // Agrona counter
private final int lagSequencesSlot;                         // Agrona counter
```

**Key method:**

```java
public void checkLag() {
    long tailSeqNo = sequencerLogTransport.tailSequenceNo();
    for (InstrumentProcessor p : processors) {
        long lag = tailSeqNo - p.lastAppliedSeqNo();
        countersManager.setCounterValue(lagSequencesSlot, lag);
        if (lag > lagAlertThreshold) {
            logger.warn("Standby lag {} sequences exceeds threshold {}", lag, lagAlertThreshold);
            countersManager.incrementCounter(lagAlertCounterSlot);
        }
    }
}
```

**Thread safety:** Called on a background thread. Reads `tailSequenceNo()` from `SequencerLogTransport` (Chronicle Queue tailer position, thread-safe read). Reads `lastAppliedSeqNo()` from `InstrumentProcessor` via a `volatile long` field.

---

### `MatchingHaMetrics` (`market-matching`)

**Package:** `com.soliscode.market.matching`

**Responsibility:** Static constants and helper methods for Agrona counter slot names related to HA. Follows the same pattern as `SequencerMetrics`.

**Counter slots:**

| Counter name | Description |
|---|---|
| `matching.ha.standby.lag.sequences` | Current standby lag (sequences behind log tail) |
| `matching.ha.standby.lag.alert.total` | Cumulative number of lag-threshold crossings |
| `matching.ha.heartbeat.miss.total` | Cumulative heartbeat miss events |
| `matching.ha.replay.failure.total` | Cumulative replay failures (fatal, triggers process exit) |
| `matching.ha.triggered.pending.submitted.total` | Synthetic stop commands submitted on lease acquisition |
| `matching.ha.event.routing.active` | 1 when lease is held and events are being routed to live SPSC queues; 0 in standby mode |

---

## Modified Classes

### `StopList` (`market-matching`)

**Changes:**

1. `StopEntry.state` already encodes `RESTING=0`, `TRIGGERED_PENDING=1`, `REMOVED=2`. No state enum change needed.
2. Add `getTriggeredPendingCount()` — already declared in the existing module design, verify it counts entries with `state == TRIGGERED_PENDING`.
3. Add `collectTriggeredPending(List<StopEntry> out)` — iterates both `buyStopsByPrice` and `sellStopsByPrice`, collects all entries with `state == TRIGGERED_PENDING` into the provided pre-allocated list. Called on lease acquisition. No allocation (the output list is pre-allocated by the caller).

**Trigger/state transition in standby mode:**

When `InstrumentProcessor` detects a trigger while `leaseHolder.isHeld()` is false (standby role):
- `StopEntry.state` is advanced from `RESTING` to `TRIGGERED_PENDING`
- The `StopList` retains the entry (it is NOT removed from the price-level index)
- No synthetic `MatchingCommand` is submitted to the sequencer
- `checkTriggers()` does NOT return the entry for immediate processing; it advances state and skips the entry

When `InstrumentProcessor` detects a trigger while `leaseHolder.isHeld()` is true (primary role):
- `StopEntry.state` is advanced from `RESTING` to `TRIGGERED_PENDING`
- A synthetic `MatchingCommand` is constructed and submitted to the sequencer
- When the sequencer log delivers that command back, `OrderManager` applies it and returns the `StopEntry` to the pool (state `REMOVED`)

**On lease acquisition (promotion to primary):**

`InstrumentProcessor.onLeaseAcquired()` is called by `LeaseHolder` (indirectly, via a volatile flag poll on the matching thread — no cross-thread call). The method:
1. Calls `stopList.collectTriggeredPending(triggeredPendingList)` for each instrument
2. For each `StopEntry` in the list, constructs a synthetic `MatchingCommand` and submits it via the sequencer transport
3. Each submitted command is idempotent: if the crashed primary had already submitted and the log has it, `InstrumentProcessor.processCommand()` applies it and the `OrderManager` skips the second submission (the order is already in `REMOVED` state or was fully processed — `orderStates.get(orderId)` returns null or terminal state)
4. Reconfigures `eventRouting` from `NullSpscSink` to the pre-established live SPSC queues (event log writes continue unchanged)
5. Records `matching.ha.triggered.pending.submitted.total` for each stop submitted

---

### `InstrumentProcessor` (`market-matching`)

**Changes:**

1. **`leaseHolder` field:** already declared in the module design. Expose `lastAppliedSeqNo()` as a `volatile long` field read by `StandbyLagMonitor`.

2. **Event routing switch:** `routeEvent(MatchingEvent event)` checks `leaseHolder.isHeld()` before each SPSC write:
   ```java
   private void routeEvent(MatchingEvent event) {
       if (!leaseHolder.isHeld()) return;  // standby: discard
       long token = leaseHolder.currentFencingToken();
       SpscArrayQueue<MatchingEvent> queue = sessionQueues.get(sessionId);
       if (queue == null || !queue.offer(event)) {
           countersManager.incrementCounter(outboundDropSlot);
       }
   }
   ```
   The fencing token is passed as an associated value with each write in transport implementations that support fencing; in the in-process case the token is checked but not transmitted.

3. **Null sink in standby:** when `isHeld()` is false, `routeEvent()` returns immediately. `BookChanged` events are similarly suppressed: `emitBookChangedIfNeeded()` checks `isHeld()` before writing to the BookChanged queue.

4. **Promotion detection (polling):** `processCommand()` checks a volatile boolean `promotionPending` (set by `LeaseHolder`) at the start of each command. When `true`:
   - Calls `onLeaseAcquired()` (see above)
   - Clears `promotionPending`
   - Sets `matching.ha.event.routing.active` Agrona counter to 1
   This ensures promotion happens on the matching thread itself — no cross-thread mutation of matching state.

5. **Pre-established connections:** at startup (in both primary and standby modes), `InstrumentProcessor` holds references to all per-session SPSC queues. In standby mode these connections exist but are not written to. On promotion, routing is enabled by the `isHeld()` gate already in place.

6. **Synthetic command submission path (Topology B/C):** when a stop triggers in primary mode, the synthetic `MatchingCommand` is submitted through the sequencer transport (not applied inline on the matching thread). The sequencer assigns a sequence number; the command returns via the log and is applied by `InstrumentProcessor.processCommand()` in strict sequence order. This preserves the sequencer log as the single source of truth.

7. **Synthetic command submission path (Topology A):** in Topology A (`InMemoryLeaseManager`, single process), `isHeld()` is always true and there is no standby. Triggered stops are submitted inline (direct recursive call within the matching thread, as currently documented). Feature 012 does not change Topology A behavior.

---

### `LeaseHolder` (`market-matching`)

**Changes (from existing design — making explicit what the implementation must do):**

`LeaseHolder` is a background heartbeat thread (T14). It owns a `LeaseManager` instance. Key responsibilities relevant to Feature 012:

1. **Heartbeat loop:** calls `leaseManager.heartbeat(fencingToken)` every `heartbeat-interval-seconds`. On failure, increments `matching.ha.heartbeat.miss.total`, logs WARN. After TTL expiry, etcd revokes the lease; `isHeld()` transitions to false.

2. **`isHeld()` volatile flag:** `LeaseHolder` maintains a `volatile boolean leaseHeld` updated by the watcher thread when etcd signals lease expiry or acquisition. `InstrumentProcessor` reads this on every hot-path call — a single volatile read, no contention.

3. **`tryAcquire` loop (standby mode):** polls the etcd lease key every 1 second on the background thread. On success, sets `leaseHeld = true`, stores the new fencing token, and sets `promotionPending = true` on each `InstrumentProcessor`.

4. **`promotionPending` flag:** a `volatile boolean` per `InstrumentProcessor`. Set by `LeaseHolder.tryAcquire()` on the background thread; read and cleared by `InstrumentProcessor.processCommand()` on the matching thread. This is the single cross-thread signal that triggers promotion processing. No other matching state is mutated by the background thread.

5. **Planned handoff:** `LeaseHolder` exposes `releaseLease(long fencingToken)` called by the admin API handler (Feature 021). Before release, the matching layer fully processes all cascading stop triggers (no `TRIGGERED_PENDING` entries remain). Then `leaseManager.release(token)` is called; `leaseHeld` is set to false; event routing gates close.

---

### `EtcdLeaseManager` (`market-matching`)

**New class** (referenced in java-conventions.md and module design but not yet implemented).

**Package:** `com.soliscode.market.matching`

**Responsibility:** Implements `LeaseManager` (from `market-api`) using jetcd. Three concurrent concerns run on dedicated daemon threads (created by `EtcdLeaseManager`, not by `market-app`):

| Thread | Concern |
|--------|---------|
| Heartbeat thread | `LeaseKeepAliveObserver.onNext()` callback from jetcd gRPC streaming keep-alive |
| Watcher thread | etcd `Watch` on the lease key; fires on expiry or deletion |
| Acquire loop | Polls `leaseClient.grant(ttl)` + `kvClient.putIfAbsent(leaseKey, "", leaseId)` at 1 s interval (standby only) |

**fencing token:** the etcd global revision returned from the `txn` response on `putIfAbsent`. Each successful lease acquisition yields a strictly higher revision than any previous holder.

**`isHeld()` implementation:**

```java
private volatile boolean held = false;
private volatile long fencingToken = -1L;

public boolean isHeld() { return held; }
public long currentFencingToken() { return fencingToken; }
```

Both `held` and `fencingToken` are written by the watcher/acquire threads and read by the matching thread (T5). Single volatile read on the hot path; no lock required.

**Lease check on write (fencing-on-write for sequencer):** `EtcdLeaseManager` also exposes `verifyFencingToken(long token)` used by `SequencerProcessor` before each Chronicle Queue append (see below).

---

### `InMemoryLeaseManager` (`market-matching`)

**Changes:** None required for Feature 012. `InMemoryLeaseManager` uses `AtomicBoolean` + `AtomicLong` fencing token; `isHeld()` always returns `true` in single-process Topology A. The HA promotion path is never triggered in Topology A.

---

### `SequencerProcessor` (`market-sequencer`)

**Changes:** Add lease-check-on-write guard per ADR 010 §Fencing-on-write invariant.

Before each `logWriter.append(seqNo, receiveBuffer, payload.remaining())` call:

```java
if (leaseCheckOnWrite && !leaseManager.isHeld()) {
    logger.fatal("Sequencer lost lease before write at seqNo {}; terminating", nextSequenceNumber);
    System.exit(1);
}
```

- `leaseCheckOnWrite` is a `boolean` read from `market.sequencer.lease-check-on-write` (default `true`; set `false` only in non-production single-node environments per ADR 010).
- `leaseManager` is a `LeaseManager` instance injected by `market-app`. In Topology A, `EmbeddedSequencer` is used instead of `SequencerProcessor` and no lease check is needed.
- In Topology B/C, the `LeaseManager` for the sequencer is a distinct instance from the matching-layer `LeaseManager`, with a sequencer-namespaced lease key (e.g. `market/sequencer/lease/shard-0`).

**New field on `SequencerProcessor`:**

```java
private final LeaseManager leaseManager;    // injected
private final boolean leaseCheckOnWrite;    // from config
```

No change to the `SequencerProcessor` constructor's existing parameters beyond adding these two.

---

### `SnapshotWriter` + `SequencerLogReplayer` (`market-matching`)

**No functional changes for Feature 012.** Both classes are used identically for the warm standby warmup sequence. `SequencerLogReplayer` is called at startup in both primary mode (recovery) and standby mode (warm-up from latest snapshot to log tail). No code changes needed; the standby startup runs the same startup sequence as a primary but with `NullSpscSink` routing (events written to the local event log; SPSC delivery suppressed until lease acquisition).

---

## Data Flow

### Warm Standby Startup

```
market-app wires standby InstrumentProcessor with:
  - leaseHolder (LeaseHolder, isHeld() = false initially)
  - NullSpscSink routing (events written to local event log; SPSC delivery suppressed until isHeld() true)
  - Pre-established SpscArrayQueue references (connections open but unused)

Phase 1: Recovery
  SnapshotLoader.load(instrumentId) → OrderManager + ClobMatchingEngine + StopList
  SequencerLogReplayer.replay(snapshotSeqNo → log tail)
    → InstrumentProcessor.processCommand() per entry
    → events written to local event log; SPSC delivery suppressed via NullSpscSink (isHeld() = false)

Phase 2: Steady-state tailing
  matching-{N} thread tails SequencerLogTransport continuously
  InstrumentProcessor.processCommand() applies each sequenced command
  Events written to local event log; SPSC suppressed via NullSpscSink
  LeaseHolder background thread polls etcd for lease availability
  StandbyLagMonitor.checkLag() called periodically

Phase 3: Promotion (lease acquired)
  LeaseHolder.tryAcquire() succeeds → fencingToken set → promotionPending = true
  Next processCommand() call detects promotionPending:
    onLeaseAcquired():
      stopList.collectTriggeredPending(list)
      for each StopEntry in list:
        construct synthetic MatchingCommand
        submit to sequencer transport
        increment matching.ha.triggered.pending.submitted.total
      eventRouting = LIVE (isHeld() now true → routeEvent() writes to SPSC queues)
      set matching.ha.event.routing.active = 1
  processCommand() continues from current log position
```

### Planned Handoff (operator-initiated)

```
Operator → Admin API: initiate planned handoff
Admin API:
  check matching.ha.standby.lag.sequences <= handoff-max-lag-sequences
  reject if exceeded

Primary InstrumentProcessor:
  process all commands to current log tail
  resolve all cascading TRIGGERED_PENDING stops
  verify stopList.getTriggeredPendingCount() == 0

Primary LeaseHolder:
  leaseManager.release(fencingToken)
  held = false → routeEvent() gates close immediately

Standby LeaseHolder:
  watcher thread sees lease expiry
  tryAcquire() succeeds → promotionPending = true

Standby InstrumentProcessor:
  onLeaseAcquired() (no TRIGGERED_PENDING stops remain — primary flushed them)
  begins routing events to live SPSC queues from current log position
  (within handoff-max-lag-sequences of primary's last position)

Old primary: exits cleanly
Operator: deploys updated binary as new standby → re-enters warm-standby
```

### Unplanned Failover (primary crash)

```
Primary crashes:
  etcd heartbeat misses TTL window → lease revoked automatically

Standby LeaseHolder:
  watcher thread sees lease expiry
  tryAcquire() succeeds → promotionPending = true

Standby InstrumentProcessor:
  onLeaseAcquired():
    collectTriggeredPending and submit synthetic commands (idempotent)
  begins routing events from current log position
  catches up to log tail (commands accumulated during TTL window applied in order)

Session layer:
  detects primary TCP disconnect
  FIX clients reconnect, ResendRequest / SequenceReset exchange
  EventLogCatchUpReader re-tails matching event log from SessionEventLogWatermark position
  ExecutionReportBuilder replays fills into QFJ message store

Operator:
  deploys repaired primary as new standby → system returns to warm-standby steady state
```

### Sequencer Active-Passive Failover

```
Sequencer primary crashes:
  Passive sequencer starts
  SequenceNumberStore.read() → last persisted seqNo N_store
  Scan Chronicle Queue log tail → last appended seqNo N_log
  if N_store > N_log:
    log WARN "SequenceNumberStore ahead of log tail; using log tail"
    use N_log as authoritative last-assigned seqNo
  else:
    use N_log (log tail always authoritative per ADR 010)
  resume appending from N_log + 1

Matching primary and standby:
  continue tailing SequencerLogTransport from last confirmed position
  SequencerLogTransport.poll() blocks until new entries appear (Chronicle Queue semantics)
  commands accumulated in session MPSC queues during gap are applied in order when new sequencer resumes
```

---

## Configuration

All keys from the system-design documents are carried through unchanged:

| Config key | Type | Default | Description |
|---|---|---|---|
| `market.lease.etcd.ttl-seconds` | int | 10 | etcd lease TTL; governs unplanned failover detection window |
| `market.lease.etcd.heartbeat-interval-seconds` | int | 3 | Heartbeat renewal interval; must be ≤ `ttl-seconds / 2` |
| `market.lease.etcd.endpoints` | String (comma-separated) | `localhost:2379` | jetcd endpoint list; one node for Topology B, three-node cluster for Topology C |
| `market.lease.etcd.lease-key-prefix` | String | `market/matching/lease/shard-` | etcd key prefix; shard ID appended at runtime |
| `market.lease.etcd.acquire-poll-interval-seconds` | int | 1 | Standby polling interval for lease availability |
| `market.matching.ha.standby-lag-alert-threshold` | int | 10000 | Lag (sequences) above which WARN is emitted and counter incremented |
| `market.matching.ha.handoff-max-lag-sequences` | int | 100 | Maximum standby lag for planned handoff to proceed |
| `market.sequencer.ha.failover-buffer-seconds` | int | 30 | Used to size session MPSC inbound queue for sequencer failover window |
| `market.sequencer.lease-check-on-write` | boolean | true | Enable fencing-on-write guard in `SequencerProcessor`; set false only in non-production single-node environments |
| `market.sequencer.lease.etcd.lease-key-prefix` | String | `market/sequencer/lease/shard-` | etcd key prefix for sequencer lease (distinct from matching-layer lease) |

**Validation rules** added to `MarketConfigValidator`:

| Constraint | Condition | Error |
|---|---|---|
| Heartbeat ≤ TTL/2 | `heartbeat-interval-seconds > ttl-seconds / 2` | `"heartbeat-interval-seconds must be ≤ ttl-seconds / 2"` |
| Handoff lag positive | `handoff-max-lag-sequences < 0` | `"handoff-max-lag-sequences must be ≥ 0"` |
| Lag alert threshold positive | `standby-lag-alert-threshold < 0` | `"standby-lag-alert-threshold must be ≥ 0"` |
| etcd endpoints present in B/C | `market.topology = MULTI_PROCESS_LOCAL or MULTI_MACHINE` and `etcd.endpoints` absent | `"market.lease.etcd.endpoints is required in Topology B/C"` |

**`MarketProperties` record change:**

Add a nested `Ha` record under `matching`:

```java
public record Ha(
    int standbyLagAlertThreshold,
    int handoffMaxLagSequences
) {}
```

And under `lease.etcd`:

```java
public record EtcdLease(
    int ttlSeconds,
    int heartbeatIntervalSeconds,
    String endpoints,
    String leaseKeyPrefix,
    int acquirePollIntervalSeconds
) {}
```

---

## Error Handling

| Condition | Class | Behavior |
|---|---|---|
| Heartbeat miss (etcd unreachable < TTL) | `EtcdLeaseManager` / `LeaseHolder` | Log WARN; increment `matching.ha.heartbeat.miss.total`; continue retrying. No failover triggered until TTL expires |
| Heartbeat miss (> TTL elapsed) | etcd server | etcd revokes lease automatically; `isHeld()` → false via watcher thread; standby detects and acquires |
| Standby lags beyond `handoff-max-lag-sequences` at handoff time | Admin API handler (Feature 021) | Reject handoff request with error message; primary continues; operator must wait or increase threshold |
| Standby replay failure (corrupt Chronicle Queue segment) | `SequencerLogReplayer` | Log FATAL with shard and seqNo; increment `matching.ha.replay.failure.total`; `System.exit(1)`. Primary unaffected. Operator deploys new standby from latest snapshot |
| Split-brain: stale primary writes after new primary acquires | `EtcdLeaseManager.isHeld()` / fencing token | Stale primary's `isHeld()` returns false; `routeEvent()` discards events; no SPSC writes occur. If fencing token is checked by transport, writes with lower token are rejected |
| TRIGGERED_PENDING stop submitted twice | `InstrumentProcessor` / `OrderManager` | Second submission: `orderStates.get(orderId)` returns null (order already terminal) or entry is in `REMOVED` state; `OrderManager` silently skips (no-op); no duplicate fill event generated |
| Both primary and standby attempt handoff simultaneously | etcd CAS (`putIfAbsent`) | Only one `tryAcquire()` succeeds; the other sees a non-null key and continues polling |
| etcd down at planned handoff time | Admin API | Reject handoff: `leaseManager.tryAcquire()` call as part of pre-handoff standby check fails; operation cancelled |
| Sequencer `SequencerLogWriter.append()` fails | `SequencerProcessor` | Already documented in Feature 009: log FATAL, terminate sequencer process |
| Sequencer fencing-on-write check fails | `SequencerProcessor` | Log FATAL; `System.exit(1)`. New sequencer primary already active; this guards against a paused former-primary resuming |
| `SequenceNumberStore` ahead of log tail on sequencer restart | `SequenceNumberStore` / `SequencerProcessor` startup | Log WARN; use log tail value as authoritative last-assigned seqNo; resume from `logTailSeqNo + 1` (Rule RU-10) |

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Java implementation |
|---|---|---|
| AC-HA-01 | Standby maintains complete order book by tailing sequencer log; events written to local event log; SPSC delivery suppressed via `NullSpscSink` until lease acquisition | `InstrumentProcessor.routeEvent()` gates SPSC writes on `leaseHolder.isHeld()`; `EventLogWriter` writes unconditionally; standby tails `SequencerLogTransport` identically to primary |
| AC-HA-02 | Standby pre-establishes outbound Transport connections; on lease acquisition event routing begins immediately | `market-app` wiring creates all per-session `SpscArrayQueue` references at startup for both primary and standby; `onLeaseAcquired()` switches routing gate, no new queue creation |
| AC-HA-03 | TRIGGERED_PENDING stops submitted on lease acquisition; duplicates handled idempotently | `StopList.collectTriggeredPending()` + synthetic command submission in `onLeaseAcquired()`; `OrderManager` skips terminal/absent orders |
| AC-HA-04 | Standby lag metric exposed and alertable threshold configurable | `StandbyLagMonitor.checkLag()` writes `matching.ha.standby.lag.sequences`; threshold from `market.matching.ha.standby-lag-alert-threshold` |
| AC-RU-01 | Planned handoff blocked if standby absent or lagging | Admin API handler reads `matching.ha.standby.lag.sequences` Agrona counter; rejects if > `handoff-max-lag-sequences` |
| AC-RU-02 | On planned handoff, primary fully resolves cascading stops before lease release | `InstrumentProcessor` drains all commands to log tail; `stopList.getTriggeredPendingCount()` verified == 0 before `leaseManager.release()` |
| AC-RU-03 | Lease release at seqNo N atomic; standby produces events from N+1; no skips or double-production | Sequencer log is append-only and monotonically sequenced; `isHeld()` gate ensures old primary stops at N; standby continues from its current position (within `handoff-max-lag-sequences` of N) |
| AC-RU-04 | After lease release, old primary shuts down; updated binary starts as new standby | `LeaseHolder.releaseLease()` triggers graceful shutdown in `market-app`; new binary goes through the same `SnapshotLoader` + `SequencerLogReplayer` startup sequence |
| AC-RU-05 | Session layer and FIX connections intact throughout planned update | Session layer holds its own etcd lease (Feature 014); matching-layer handoff is invisible to the session layer SPSC consumers |
| AC-RU-06 | Standby detects lease expiry within TTL and acquires | `EtcdLeaseManager` watcher thread detects TTL expiry; `tryAcquire()` succeeds within one poll interval (default 1 s) |
| AC-RU-07 | After crash failover, TRIGGERED_PENDING stops submitted idempotently | Same `onLeaseAcquired()` path as planned handoff |
| AC-RU-08 | FIX clients reconnect after crash; sequence number resync; no order state lost | Order state preserved in matching layer (standby had full book); session layer `EventLogCatchUpReader` replays fills from `SessionEventLogWatermark`; QFJ handles `ResendRequest` / `SequenceReset` |
| AC-RU-09 | Failed primary deployed as new standby; system returns to steady state | Operator runs the same binary with standby role configuration; identical startup sequence to original warm standby |
| AC-RU-10 | Sequencer failover: passive reads log tail as authoritative last seqNo; if store > log tail WARN and use log tail | `SequencerProcessor` startup reads Chronicle Queue tail position; compares to `SequenceNumberStore.read()`; WARN on mismatch; resumes from `logTailSeqNo + 1` |
| AC-RU-11 | During sequencer failover, matching layer continues tailing; applies commands when new sequencer resumes | `SequencerLogTransport.poll()` returns null while no new entries exist; matching thread spins; commands accumulated in session MPSC queues are delivered once new sequencer resumes |

---

## Concurrency Notes

### Thread roles and ownership

| Thread | Role in HA | Key state owned |
|---|---|---|
| `matching-{N}` (T5) | Applies sequenced commands; checks lease gate on every `routeEvent()` and `emitBookChangedIfNeeded()` call; handles `promotionPending` promotion at start of each `processCommand()` | `OrderBook`, `StopList`, `OrderManager`, `lastAppliedSeqNo` (volatile) |
| `lease-heartbeat` (T14) | Heartbeats etcd TTL lease; sets `held` volatile boolean on lease expiry; sets `promotionPending` volatile boolean on acquisition | `EtcdLeaseManager.held` (volatile), `promotionPending` per `InstrumentProcessor` (volatile) |
| `metrics-reporter` (T9) | Calls `StandbyLagMonitor.checkLag()` periodically | Reads `lastAppliedSeqNo` (volatile, matching thread writes) and `tailSequenceNo()` (Chronicle Queue tailer, thread-safe) |

### Volatile reads on the hot path

- `leaseHolder.isHeld()` — one volatile boolean read per `routeEvent()` call, per `BookChanged` emission. No contention. JIT-friendly: predictable branch (primary: always true; standby: always false).
- `lastAppliedSeqNo` — declared `volatile long` on `InstrumentProcessor`. Written by matching thread after each command; read by `StandbyLagMonitor` (T9). The slight lag in the reader seeing the latest value is acceptable for a monitoring metric.
- `promotionPending` — `volatile boolean` on `InstrumentProcessor`. Written by `LeaseHolder` background thread on acquisition; read-and-cleared by matching thread at the start of `processCommand()`.

### No matching-thread blocking

The `LeaseHolder` background thread never calls any method that is synchronised on, or locked by, the matching thread. The two cross-thread signals (`held` volatile, `promotionPending` volatile) are non-blocking writes. The matching thread never waits for etcd or the background thread.

### Cascade depth and TRIGGERED_PENDING interaction

If a stop order triggers on the standby (cascade would normally recurse), the standby advances the `StopEntry` to `TRIGGERED_PENDING` and does not recurse. On promotion, `onLeaseAcquired()` submits one synthetic command per `TRIGGERED_PENDING` entry. The sequencer assigns sequence numbers to these synthetic commands; they arrive on the matching log and are processed in strict order. Any cascade triggered by those fills will be handled with `isHeld()` now true, so the cascade proceeds normally. Cascade depth limiting still applies.

### Pool allocation during TRIGGERED_PENDING submission on promotion

Synthetic `MatchingCommand` objects for stop submission are drawn from the pre-allocated `syntheticPool` already on `InstrumentProcessor`. The number of `TRIGGERED_PENDING` stops that can accumulate is bounded by `order-state-pool-size`, which is validated at startup to be ≥ `max-resting-orders`. Pool exhaustion during `onLeaseAcquired()` submission follows the normal `REJECT`/`THROW` policy and does not occur in correctly-sized deployments.

---

## Dependencies on Other Features

| Feature | Dependency type | Description |
|---|---|---|
| Feature 009 — Persistence | Prerequisite | `SnapshotLoader`, `SequencerLogReplayer`, `WatermarkStore`, `EventLogWriter`, `SequencerLogTransport` are all pre-existing; Feature 012 relies on them for standby warmup and recovery |
| Feature 021 — Operator Admin API | Consumer | The planned handoff protocol is triggered by the Admin API; `LeaseHolder.releaseLease()` is called from the admin command handler defined in Feature 021 |
| Feature 014 — Session HA | Related | Session layer has its own etcd lease (independent of matching-layer lease); session layer `EventLogCatchUpReader` handles replay after unplanned failover; both features must be designed consistently but do not depend on each other at the Java level |
| Feature 010 — Observability | Consumer | HA metrics counter slots (`MatchingHaMetrics`) are bridged by `MetricsReporter` (T9) into Micrometer, following the same pattern as all other Agrona counter slots |
