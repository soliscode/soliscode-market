# Feature Implementation Design: 014 — Session Layer High Availability

> Source: docs/system-design/features/014-session-ha/
> Status: Design complete (requirements and design.md finalised; implementation pending)

---

## Summary

Session layer HA is achieved through fast, deterministic restart rather than a warm standby. On every process restart (crash or planned), the session layer executes a four-phase recovery sequence before admitting Logon requests: (1) reference price reload, (2) QFJ `FileStore` load, (3) `OrderContextStore` replay from the Chronicle Queue append log, (4) event log catch-up from `SessionEventLogWatermark` to current event log tail. Phase 4 is gated on the matching layer's `RecoveryHealthIndicator` reaching `RECOVERED`. Once both replay phases are confirmed by `RecoveryHealthIndicator` (session-scoped), the FIX acceptor opens. No fill is silently lost because fills that arrived during the outage accumulate in the durable event log and are replayed into the QFJ `FileStore` as `ExecutionReport` messages, making them available for `ResendRequest` delivery on reconnect.

For planned updates, a `QuiescenceMonitor` gates shutdown behind a configurable quiescence condition — zero commands, zero active RFQs, and empty outbound queues all holding for `min-quiet-seconds` — minimising catch-up work on the next restart. After unplanned matching-layer failover, a per-shard `eventSeqNo` high-water guard in `DuplicateEventFilter` (also called from `ExecutionReportBuilder`) prevents duplicate `ExecutionReport` delivery when the new matching primary re-produces events the old primary already delivered.

This feature adds no new Maven modules. All work is confined to `market-session` (new and modified classes) and `market-app` (recovery orchestration, config validation, and `RecoveryHealthIndicator` integration).

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-session` | New classes | `SessionEventLogWatermark`, `EventLogCatchUpReader`, `QuiescenceMonitor`, `ReferencePriceStore` interface, `FileReferencePriceStore`, `JdbcReferencePriceStore`, `DuplicateEventFilter` |
| `market-session` | Modified classes | `MarketAcceptor` — Logon gate until `recoveryComplete`; `ExecutionReportBuilder` — dedup guard integration; `OrderContextStore` — Chronicle Queue replay path; `SessionHandler` — quiescence metric updates |
| `market-app` | Modified classes | `RecoveryHealthIndicator` — session-scoped two-flag gate; `MarketConfigValidator` — `quiescence.min-quiet-seconds` required in Topology B/C; `TopologyBCConfiguration` — wires all new session-HA beans |

No changes to `market-api`, `market-transport`, `market-matching`, or `market-sequencer` are required.

---

## SBE Wire Format Changes

No new SBE templates are required. The existing `MatchingEvent` (templateId=2, 52 bytes) schema already carries `eventSeqNo` at offset 42 (field id=8, int64), which is the sole wire format dependency for the dedup guard. No field additions are needed.

**Relevant existing field:**

| Message | Field | Offset | Size | Significance |
|---------|-------|--------|------|--------------|
| `MatchingEvent` | `eventSeqNo` | 42 | 8 | Chronicle Queue index assigned by `EventLogWriter` at append time; monotonically increasing per shard; 0 in Topology A (dedup guard disabled) |

---

## New Classes

### `SessionEventLogWatermark` (`com.soliscode.market.session`)

**Purpose:** Durable record of the last matching-layer event log position successfully processed by the session layer. Written after every event batch during live operation and after graceful shutdown. Read at startup to determine the catch-up start position.

**Module:** `market-session`
**Thread affinity:** Session thread (live updates); startup recovery thread (read); graceful shutdown hook (final record)
**Dependencies:** None beyond JDK `FileChannel`

**Key methods:**
```java
// Constructor — opens or creates the watermark file at the configured path.
// Reads the stored position on construction (for startup use).
SessionEventLogWatermark(Path watermarkPath)

// Read the last persisted position.
// Returns 0 if the file is absent or corrupt (< 8 bytes) — in that case logs WARN.
long read()

// Persist position via FileChannel.write() + FileChannel.force(true).
// On fsync failure: logs FATAL, then throws WatermarkFsyncException
// (caller must terminate the session process — SL-02).
void advance(long position)

// Returns the position loaded at construction time (no I/O on this call).
long lastKnownPosition()
```

**File format:** Single 8-byte big-endian `long` written at offset 0. The file is created at `market.persistence.session-event-watermark-path` (default: `{market.persistence.session-log-dir}/session_event_watermark.dat`).

**Absent / corrupt file policy:** If the file does not exist or its length is not exactly 8 bytes, `read()` logs WARN with the detected byte count and returns 0. Catch-up then begins from the earliest available event log segment. This is the safe fallback — the worst outcome is redundant `ExecutionReport` entries if the QFJ `FileStore` was also reset, but no fills are lost.

---

### `EventLogCatchUpReader` (`com.soliscode.market.session`)

**Purpose:** On startup, reads the matching-layer event log from the last-known `SessionEventLogWatermark` position to the current tail and stores the resulting `ExecutionReport` messages in the QFJ `FileStore` so that reconnecting clients can retrieve them via `ResendRequest`.

**Module:** `market-session`
**Thread affinity:** Dedicated recovery thread (started by `market-app`; terminates after catch-up completes)
**Dependencies:** `OrderContextStore`, `ExecutionReportBuilder`, `SessionEventLogWatermark`; Chronicle Queue tailer injected by `market-app` (Topology B: local tailer; Topology C: `EventLogRelayTransport`)

**Key method:**
```java
/**
 * Runs the complete catch-up phase.
 *
 * Preconditions:
 *   - The matching layer's RecoveryHealthIndicator must already be RECOVERED
 *     before this method is called (enforced by the startup orchestrator in market-app).
 *   - OrderContextStore must be fully rebuilt (replay phase complete) before
 *     this method is called.
 *
 * On completion:
 *   - All MatchingEvents between watermark and current event log tail have been
 *     converted to ExecutionReports and stored in the QFJ FileStore.
 *   - SessionEventLogWatermark is advanced to the event log tail position.
 *   - lastProcessedEventSeqNo[shard] in DuplicateEventFilter is primed.
 *   - Returns normally to indicate catch-up is complete.
 *
 * On error:
 *   - Chronicle Queue read error: logs FATAL, throws CatchUpReadException.
 *   - Session.send() failure during catch-up: logs FATAL, throws CatchUpSendException.
 *   - Caller (market-app startup) must terminate the session process on any exception.
 *
 * @param recoveryTimeoutMs maximum wall-clock ms to spend on catch-up;
 *                          0 = unlimited (market.session.recovery-timeout-seconds = 0).
 *                          On expiry: logs FATAL, throws CatchUpTimeoutException.
 */
void run(long recoveryTimeoutMs)
```

**Event log gap handling:** If the watermark points before the earliest retained event log segment, `EventLogCatchUpReader` logs ERROR with the gap range (including the affected instruments and approximate time range), increments `session.event.log.gap.total`, and begins replay from the earliest available segment. Fills in the gap are absent from the QFJ `FileStore`; affected clients cannot retrieve those specific fills via `ResendRequest` (they will see a gap in sequence numbers and may need to reconcile via another channel). The session process does not terminate — service continuity is preserved.

**`RECOVERY_FENCE` handling:** If a `RECOVERY_FENCE` event (Rule P-19 from Feature 009) is encountered during catch-up, the reader skips all events in the orphan range `[eventLogSafePosition, RECOVERY_FENCE_index)` without producing `ExecutionReport`s for them. The `RECOVERY_FENCE` event itself does not update `lastProcessedEventSeqNo`.

**`lastProcessedEventSeqNo` priming:** After processing each `MatchingEvent`, `EventLogCatchUpReader` records the `eventSeqNo`. At the end of catch-up, it calls `DuplicateEventFilter.primeFromCatchUp(shardId, highWaterEventSeqNo)` to initialise the guard before the FIX acceptor opens.

---

### `QuiescenceMonitor` (`com.soliscode.market.session`)

**Purpose:** Monitors three conditions and declares quiescence for planned-update gating. When quiescence is reached (or forced after timeout), triggers the graceful shutdown sequence.

**Module:** `market-session`
**Thread affinity:** Dedicated low-priority monitor thread (`quiescence-monitor`), started when the operator signals update intent

**Constructor dependencies:**
```java
public QuiescenceMonitor(
    SessionDispatcher sessionDispatcher,          // for command rate sampling
    ActiveRfqSet activeRfqSet,                    // for active RFQ count
    List<SpscArrayQueue<?>> outboundQueues,       // per-session outbound queues
    CountersManager countersManager,              // for Agrona off-heap counters
    int minQuietSeconds,
    int maxWaitSeconds,
    QuiescenceTimeoutAction timeoutAction,        // ALERT or FORCE
    GracefulShutdownCallback shutdownCallback     // called when quiescence is declared
)
```

**Quiescence conditions (all must hold simultaneously):**
1. `MatchingCommand` submission rate to the sequencer MPSC queue = 0 for at least `minQuietSeconds`
2. `ActiveRfqSet.size()` = 0 for at least `minQuietSeconds`
3. Sum of `SpscArrayQueue.size()` across all per-session outbound queues = 0 for at least `minQuietSeconds`

**Sampling:** All three conditions are sampled once per second via `LockSupport.parkNanos(1_000_000_000L)`. The monitor uses a rolling quiet-seconds counter that resets to zero whenever any condition is non-zero.

**Metrics exposed (via Agrona `CountersManager`):**

| Counter name | Type | Description |
|-------------|------|-------------|
| `session.quiescence.command.rate` | gauge | Current 1-second command rate |
| `session.quiescence.active.rfqs` | gauge | Current active RFQ count |
| `session.quiescence.outbound.depth` | gauge | Total outbound queue depth across all sessions |
| `session.quiescence.timeout.total` | counter | Incremented each time the max-wait timeout fires (ALERT mode) |

**Blocking condition logging:** On each sample where quiescence is not yet achieved, `QuiescenceMonitor` emits a structured log entry at DEBUG. Every `maxWaitSeconds` when `timeout-action=ALERT`, it escalates to WARN and names the blocking condition (e.g. `"active RFQs=3"`).

**Timeout handling:**
- `ALERT` (default): after `maxWaitSeconds`, emit WARN with blocking condition, increment `session.quiescence.timeout.total`, continue sampling indefinitely. The operator must intervene (resolve blocking condition or reconfigure to `FORCE`).
- `FORCE`: after `maxWaitSeconds`, proceed immediately to `shutdownCallback.initiateGracefulShutdown()` regardless of quiescence state.

**Graceful shutdown sequence (invoked via `GracefulShutdownCallback`):**
1. Send FIX `Logout` to all active sessions and trigger cancel-on-disconnect for each (standard CoD path, Feature 008).
2. Wait for all TCP connections to close (QFJ `onLogout()` callbacks confirm each).
3. Record current event log tail position as the new `SessionEventLogWatermark` via `advance()`.
4. Call `ReferencePriceStore.persist(LastTradePriceCache)` if `store-type` is `FILE` or `JDBC`.
5. Signal JVM shutdown (or call the configured `ShutdownHook`).

---

### `ReferencePriceStore` (`com.soliscode.market.session`)

Interface for persisting and loading per-instrument reference prices.

```java
public interface ReferencePriceStore {
    /**
     * Populates LastTradePriceCache from durable storage.
     * Called at startup before event-log catch-up.
     * No-op when store-type=NONE.
     */
    void loadInto(LastTradePriceCache cache);

    /**
     * Persists LastTradePriceCache to durable storage.
     * Called at graceful shutdown (quiescence sequence step 4) and on FORCE timeout.
     * No-op when store-type=NONE.
     */
    void persist(LastTradePriceCache cache);
}
```

**Implementations:**

| Class | `store-type` value | Backend | Format |
|-------|-------------------|---------|--------|
| `NoOpReferencePriceStore` (anonymous) | `NONE` | — | Both methods are no-ops |
| `FileReferencePriceStore` | `FILE` | CSV at `market.session.reference-price.file-path` | One line per instrument: `instrumentId,clobLastPx,rfqLastPx,lastUpdateSource,epochMillis` |
| `JdbcReferencePriceStore` | `JDBC` | `market_reference_prices` table via `JdbcTemplate` | All rows for all instruments; uses `MERGE INTO` / `INSERT ... ON CONFLICT UPDATE` |

Selected by `market.session.reference-price.store-type` in `market-app` wiring. `FileReferencePriceStore` requires `market.session.reference-price.file-path`; `MarketConfigValidator` enforces this at startup.

---

### `FileReferencePriceStore` (`com.soliscode.market.session`)

CSV-backed `ReferencePriceStore`. Reads all lines into `LastTradePriceCache` on `loadInto()`; writes all instruments' current prices to the file (overwrite) on `persist()`. File format is one line per instrument: `instrumentId,clobLastPx,rfqLastPx,lastUpdateSource,epochMillis`. Missing or unparseable lines for an instrument are skipped with a WARN log.

---

### `JdbcReferencePriceStore` (`com.soliscode.market.session`)

JDBC-backed `ReferencePriceStore`. Uses `JdbcTemplate` for both `loadInto()` (SELECT all rows from `market_reference_prices`) and `persist()` (UPSERT per instrument). The Flyway migration `V2__add_reference_prices.sql` creates the `market_reference_prices` table (already defined in `framework-patterns.md §6`). No new schema migration is introduced by this feature.

---

### `DuplicateEventFilter` (`com.soliscode.market.session`)

**Purpose:** Maintains per-shard `eventSeqNo` high-water marks to discard duplicate `MatchingEvent`s after an unplanned matching-layer failover (AC-SL-16).

**Module:** `market-session`
**Thread affinity:** Session thread (one `DuplicateEventFilter` instance per session thread; no sharing across sessions)

```java
public class DuplicateEventFilter {
    // One slot per matching shard; initialised to 0.
    // No synchronisation required — owned exclusively by the session thread.
    private final long[] lastProcessedEventSeqNo;

    public DuplicateEventFilter(int shardCount) {
        this.lastProcessedEventSeqNo = new long[shardCount];
    }

    /**
     * Returns true if the event should be processed; false if it is a duplicate.
     * Also advances the high-water mark if the event is new.
     * Called on every MatchingEvent drained from the per-session SPSC queue.
     *
     * In Topology A, eventSeqNo = 0 and this method always returns true.
     */
    public boolean accept(MatchingEvent event, int shardId) {
        long seqNo = event.eventSeqNo();
        if (seqNo > 0 && seqNo <= lastProcessedEventSeqNo[shardId]) {
            return false; // duplicate — discard
        }
        if (seqNo > lastProcessedEventSeqNo[shardId]) {
            lastProcessedEventSeqNo[shardId] = seqNo;
        }
        return true;
    }

    /**
     * Called by EventLogCatchUpReader at the end of catch-up to prime the guard
     * before the FIX acceptor opens.
     */
    public void primeFromCatchUp(int shardId, long highWaterEventSeqNo) {
        if (highWaterEventSeqNo > lastProcessedEventSeqNo[shardId]) {
            lastProcessedEventSeqNo[shardId] = highWaterEventSeqNo;
        }
    }
}
```

Duplicate discards increment the `session.event.duplicate.total` Agrona counter (claimed at startup from `CountersManager`).

---

## Modified Classes

### `MarketAcceptor`

**What changes:** Add a `recoveryComplete` volatile boolean flag. `onLogon()` checks this flag before accepting any connection; if false, it calls `session.sendToTarget(Logout)` and returns `RejectLogon` to QFJ, causing the client to receive a `Logout` and retry after its reconnect timer.

```java
// Added field
private volatile boolean recoveryComplete = false;

// Called by market-app startup orchestrator after both recovery phases complete
public void setRecoveryComplete() {
    this.recoveryComplete = true;
}

// Modified onLogon() — first check added before all existing checks
@Override
public void onLogon(SessionID sessionID) {
    if (!recoveryComplete) {
        Session.lookupSession(sessionID).logout("Recovery in progress — retry after reconnect");
        throw new RejectLogon("Recovery in progress");
    }
    // ... existing checks (PendingCancelAll, double-logon policy, etc.)
}
```

**Quiescence-waiting mode:** A second flag `quiescenceWaiting` (volatile boolean) is added. When set by the operator signal, `onLogon()` rejects new sessions with `"Planned maintenance — new logons disabled"` while allowing existing sessions to continue. Set by `QuiescenceMonitor` on operator signal; cleared by graceful shutdown completion.

---

### `ExecutionReportBuilder`

**What changes:** Integrate `DuplicateEventFilter` into the event processing path. Every `MatchingEvent` processed through `build()` is first checked by `DuplicateEventFilter.accept()`. If `accept()` returns false, `build()` returns `null` and the caller (`SessionHandler.drainEvents()`) skips the event.

```java
// Added field
private final DuplicateEventFilter duplicateEventFilter;

// Modified build() signature
public @Nullable Message build(MatchingEvent event, OrderContext ctx, int shardId) {
    if (!duplicateEventFilter.accept(event, shardId)) {
        // Duplicate after matching-layer failover — discard silently
        return null;
    }
    // ... existing ExecutionReport construction logic unchanged
}
```

The `shardId` is derivable from the `orderId`'s `instrumentId` via `instrumentToShardMap` (already available in `SessionHandler`), or can be passed from `SessionHandler.drainEvents()` which knows which SPSC queue it is draining (each SPSC is per-shard).

---

### `OrderContextStore`

**What changes (Topology B/C):** The Chronicle Queue append log replay path already exists conceptually; this feature makes it explicit and complete. On construction in Topology B/C, `OrderContextStore` receives a `ChronicleQueuePath` for its append log. On startup, the `replay()` method is called by `EventLogCatchUpReader` (before catch-up begins) to rebuild the in-memory maps.

```java
/**
 * Replays the entire Chronicle Queue append log from the beginning.
 * Rebuilds byOrderId and byClOrdId maps.
 * TERMINAL entries are removed from byOrderId but retained in byClOrdId
 * for D-1 duplicate ClOrdID detection.
 * Must be called before the session processes any live events or commands.
 * On Chronicle Queue read error: throws OrderContextReplayException (logs FATAL in caller).
 */
void replay()
```

The log format is the 104-byte fixed record defined in Feature 009 (`docs/system-design/features/009-persistence/design.md §Session Layer OrderContext Log`). No format changes.

---

### `SessionHandler`

**What changes:** Pass `shardId` to `ExecutionReportBuilder.build()` during `drainEvents()`. Each SPSC queue in the session is associated with a specific matching shard; the shard is known at construction time (one queue per shard per session). The `shardId` to pass is the index into the shard array that owns the queue being drained.

Additionally, `SessionHandler` increments the `session.quiescence.command.rate` Agrona counter each time it successfully enqueues a `MatchingCommand`, so that `QuiescenceMonitor` can sample it.

---

## Data Flow

### Recovery Sequence (Topology B/C, crash or planned restart)

```
market-app startup orchestrator:

Phase 1 — Reference Prices:
  ReferencePriceStore.loadInto(LastTradePriceCache)
      — seeds price band checks for events processed during catch-up

Phase 2 — QFJ FileStore:
  QuickFIX/J loads FileStore (sequence numbers, stored messages) per session
      — acceptor NOT yet opened

Phase 3 — OrderContextStore Replay:
  OrderContextStore.replay()
      — reads Chronicle Queue append log from beginning
      — rebuilds byOrderId and byClOrdId maps
      — TERMINAL entries retained in byClOrdId only

Wait: poll matching-layer RecoveryHealthIndicator until status = RECOVERED
      — blocks indefinitely (bounded by market.persistence.matching-recovery-timeout-seconds
         on the matching process side; session side bounded by
         market.session.recovery-timeout-seconds if set)

Phase 4 — Event Log Catch-Up:
  EventLogCatchUpReader.run()
      — opens Chronicle Queue tailer (Topology B) or EventLogRelayTransport (Topology C)
        at SessionEventLogWatermark.read() position
      — for each MatchingEvent in [watermark, current tail]:
          1. look up OrderContext from OrderContextStore
          2. call ExecutionReportBuilder.build() (dedup guard is bypassed during catch-up
             since we are explicitly replaying; the guard is primed at end of catch-up)
          3. call Session.send() on the QFJ session
             (allocates outbound sequence number; stores in QFJ FileStore)
          4. update OrderContext fill tracking (cumQty, leavesQty)
      — advance SessionEventLogWatermark to current tail
      — call DuplicateEventFilter.primeFromCatchUp() per shard

Phase 5 — Gate Open:
  MarketAcceptor.setRecoveryComplete()
      — RecoveryHealthIndicator (session-scoped) reports UP
  QuickFIXJ acceptor started (ports A, B, C opened)

Client reconnects:
  Client sends Logon (35=A) with MsgSeqNum = N
  QFJ resynchronises sequence numbers (ResendRequest or SequenceReset)
  Client requests ResendRequest(N, N+K) for missed fill reports
  QFJ replays from FileStore (filled during Phase 4 catch-up)
```

### Quiescence-Gated Planned Shutdown

```
Operator signals update intent (via Operator Admin API, Feature 021):
  MarketAcceptor.quiescenceWaiting = true
      — new Logons rejected; existing sessions continue

QuiescenceMonitor thread runs:
  Every 1 second: sample command rate, active RFQ count, outbound queue depths
  When all 3 conditions = 0 for min-quiet-seconds:
      — declare quiescence
      — call GracefulShutdownCallback

GracefulShutdownCallback:
  1. MarketAcceptor sends FIX Logout to all sessions; CoD triggered
  2. Wait for all onLogout() callbacks
  3. SessionEventLogWatermark.advance(currentEventLogTailPosition)
  4. ReferencePriceStore.persist(LastTradePriceCache) if configured
  5. JVM shutdown
```

### Live Operation — Dedup Guard (after recovery)

```
Matching thread → SPSC queue → SessionHandler.drainEvents():

For each MatchingEvent on SPSC:
  shardId = queue.shardId()
  if DuplicateEventFilter.accept(event, shardId):
      SessionHandler.processExecReport(event) → ExecutionReportBuilder.build()
  else:
      countersManager.incrementCounter(duplicateTotalSlot)
      continue  // discard silently
```

---

## Configuration

| Parameter | Type | Default | Description | Validation |
|-----------|------|---------|-------------|------------|
| `market.session.recovery-timeout-seconds` | int (0=unlimited) | 0 | Wall-clock seconds for the entire session cold-start recovery (OrderContextStore replay + event log catch-up combined). Clock starts at replay begin. Does NOT include time blocked waiting for the matching layer's `RECOVERED` signal. On expiry: FATAL log + process exit. | `MarketConfigValidator`: must be ≥ 0 |
| `market.session.quiescence.min-quiet-seconds` | int ≥ 0 | required | Minimum seconds all quiescence conditions must hold. **Required in Topology B/C** (`MarketConfigValidator` rejects startup if absent). In Topology A: optional and ignored. | Required for Topology B/C; `MarketConfigValidator` emits: `'market.session.quiescence.min-quiet-seconds is required for Topology B/C; set a positive value (recommended: 30)'` |
| `market.session.quiescence.max-wait-seconds` | int ≥ 0 | 0 | Max wait before fallback action; 0 = unlimited | Must be ≥ 0 |
| `market.session.quiescence.timeout-action` | enum | `ALERT` | `ALERT`: continue waiting after max-wait, WARN every max-wait-seconds. `FORCE`: proceed with logout regardless of state. | Must be `ALERT` or `FORCE` |
| `market.persistence.session-event-watermark-path` | path | `{session-log-dir}/session_event_watermark.dat` | File path for the 8-byte durable event log watermark | Required if persistence enabled; parent directory must be writable |
| `market.session.reference-price.store-type` | enum | `NONE` | `NONE`: no persistence; `FILE`: CSV file; `JDBC`: database table | Must be `NONE`, `FILE`, or `JDBC` |
| `market.session.reference-price.file-path` | path | — | Required when `store-type=FILE` | `MarketConfigValidator`: required if `store-type=FILE` |

**`MarketConfigValidator` additions for this feature:**

```java
// In MarketConfigValidator.validate():

// SL-01: quiescence.min-quiet-seconds required for Topology B/C
if (props.topology() != Topology.SINGLE_PROCESS
    && props.session().quiescence().minQuietSeconds() == null) {
    errors.add("market.session.quiescence.min-quiet-seconds is required for Topology B/C; "
        + "set a positive value (recommended: 30)");
}

// Reference price file path required when store-type=FILE
if (props.session().referencePrice().storeType() == ReferencePriceStoreType.FILE
    && props.session().referencePrice().filePath() == null) {
    errors.add("reference-price.file-path is required when store-type=FILE");
}

// Cross-layer recovery timeout: session timeout should exceed matching timeout
if (props.persistence().matchingRecoveryTimeoutSeconds() > 0
    && props.session().recoveryTimeoutSeconds() > 0
    && props.session().recoveryTimeoutSeconds()
       < props.persistence().matchingRecoveryTimeoutSeconds() + 60) {
    LOG.warn("market.session.recovery-timeout-seconds ({}) is less than "
        + "market.persistence.matching-recovery-timeout-seconds ({}) + 60s buffer — "
        + "session recovery may time out before matching recovery completes",
        props.session().recoveryTimeoutSeconds(),
        props.persistence().matchingRecoveryTimeoutSeconds());
}

// Cross-layer recovery timeout: session timeout=0 with matching timeout>0
if (props.persistence().matchingRecoveryTimeoutSeconds() > 0
    && props.session().recoveryTimeoutSeconds() == 0) {
    LOG.warn("market.session.recovery-timeout-seconds is 0 (unlimited) but "
        + "market.persistence.matching-recovery-timeout-seconds is {} — "
        + "consider setting a session timeout to prevent indefinite hangs",
        props.persistence().matchingRecoveryTimeoutSeconds());
}
```

---

## Error Handling

| Condition | Class | Behavior | Rule |
|-----------|-------|----------|------|
| `OrderContextStore` Chronicle Queue read error during replay | `OrderContextStore.replay()` | Throws `OrderContextReplayException`; `market-app` startup orchestrator catches, logs FATAL, terminates session process | SL-01 — partial recovery is not acceptable |
| `SessionEventLogWatermark` fsync failure | `SessionEventLogWatermark.advance()` | Throws `WatermarkFsyncException`; session process must log FATAL and terminate immediately | SL-02 — a stale watermark causes duplicate fill delivery on next restart |
| Watermark file absent or corrupt (not exactly 8 bytes) | `SessionEventLogWatermark.read()` | Logs WARN with path and detected byte count; returns 0; catch-up begins from earliest available event log segment | AC-SL-02b |
| Event log catch-up position before earliest retained segment | `EventLogCatchUpReader.run()` | Logs ERROR with gap range; increments `session.event.log.gap.total`; resumes from earliest available segment; does not terminate | AC-SL-03 (partial — fills in gap range are unrecoverable) |
| `Session.send()` failure during event log catch-up | `EventLogCatchUpReader.run()` | Logs FATAL; throws `CatchUpSendException`; `market-app` terminates session process — opening the acceptor with a gap in the QFJ `FileStore` is not acceptable | SL-03 |
| Client `Logon` before `recoveryComplete = true` | `MarketAcceptor.onLogon()` | Sends FIX `Logout` with `Text="Recovery in progress — retry after reconnect"`; returns `RejectLogon` | SL-04, AC-SL-17 |
| `recovery-timeout-seconds` exceeded | `EventLogCatchUpReader.run()` | Logs FATAL; throws `CatchUpTimeoutException`; `market-app` terminates session process | `market.session.recovery-timeout-seconds` |
| Quiescence never reached with `timeout-action=ALERT` | `QuiescenceMonitor` | Increments `session.quiescence.timeout.total`; emits WARN with blocking reason; waits indefinitely | SL-10 |
| Quiescence timeout with `timeout-action=FORCE` | `QuiescenceMonitor` | Calls `shutdownCallback.initiateGracefulShutdown()` immediately | SL-10 |
| Duplicate `MatchingEvent` on SPSC (matching-layer failover) | `DuplicateEventFilter.accept()` | Returns false; `SessionHandler` increments `session.event.duplicate.total`; event is discarded without constructing `ExecutionReport` | AC-SL-16 |
| `ReferencePriceStore.persist()` failure on shutdown | `FileReferencePriceStore` / `JdbcReferencePriceStore` | Logs WARN; shutdown continues — a missing reference price file is non-fatal (session will restart with stale/absent reference prices) | Graceful shutdown step 4 |

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Implementation |
|-------|-----------|---------------|
| AC-SL-01 | `OrderContextStore` rebuilt by replaying Chronicle Queue append log from beginning | `OrderContextStore.replay()` called in Phase 3 of startup sequence; full log replay enforced; no partial-replay shortcut |
| AC-SL-02 | Durable event log watermark fsynced after each event batch; fsync failure terminates session process | `SessionEventLogWatermark.advance()` calls `FileChannel.force(true)`; `WatermarkFsyncException` propagates to caller which logs FATAL and exits |
| AC-SL-02b | Absent/corrupt watermark: WARN logged; catch-up from earliest segment; no ExecType events missed while segment covers reconnect window | `SessionEventLogWatermark.read()` WARN path; `EventLogCatchUpReader` starts at position 0 |
| AC-SL-03 | Missed MatchingEvents processed on restart; ExecutionReports stored in QFJ FileStore | `EventLogCatchUpReader.run()` replay loop; `Session.send()` stores in `FileStore` |
| AC-SL-17 | Event log catch-up begins only after matching layer emits RECOVERED; session layer blocks and waits | `market-app` startup orchestrator polls `RecoveryHealthIndicator` (matching layer) before calling `EventLogCatchUpReader.run()` |
| AC-SL-04 | Logon gated until OrderContextStore rebuild and event log catch-up complete | `MarketAcceptor.recoveryComplete` flag; `onLogon()` rejects until flag is set |
| AC-SL-05 | QFJ session state persisted and loaded on restart; sequence number resynchronisation works | QFJ `FileStore` persistence is standard QFJ behaviour; Phase 2 of startup loads it before acceptor opens |
| AC-SL-06 | Operator can signal update intent; session layer enters quiescence-waiting mode | `MarketAcceptor.quiescenceWaiting = true`; `QuiescenceMonitor` thread started |
| AC-SL-07 | In quiescence-waiting mode, new Logon rejected; existing sessions continue | `MarketAcceptor.onLogon()` checks `quiescenceWaiting`; existing sessions unaffected |
| AC-SL-08 | Quiescence detected when zero commands, zero active RFQs, empty queues for min-quiet-seconds | `QuiescenceMonitor` three-condition check with rolling quiet counter |
| AC-SL-09 | QuiescenceMonitor reports blocking conditions as metrics and structured log entries | Agrona counter updates each sample; structured WARN log with blocking reason |
| AC-SL-10 | Max-wait timeout triggers ALERT or FORCE | `QuiescenceMonitor` timeout branch; `ALERT` increments counter + WARN; `FORCE` calls shutdown |
| AC-SL-11 | On quiescence (or force), session sends Logout, waits for close, records watermark, shuts down | `GracefulShutdownCallback` five-step sequence in `QuiescenceMonitor` |
| AC-SL-12 | Session layer crash does not affect matching layer | Architectural — matching layer and session layer are independent processes in Topology B/C; no implementation change needed |
| AC-SL-13 | After crash, session layer executes crash recovery before accepting Logon; quiescence gating does not apply | Same startup sequence as planned restart; `quiescenceWaiting` starts as false; recovery gate (`recoveryComplete`) still applies |
| AC-SL-14 | Clients reconnect after crash; fills available via ResendRequest | Phase 4 catch-up populates QFJ `FileStore`; standard QFJ ResendRequest handling |
| AC-SL-15 | Fills during session outage captured in event log; delivered via catch-up on restart | Matching layer writes fills to event log regardless of session availability; Phase 4 catch-up reads them |
| AC-SL-16 | Duplicate MatchingEvents after matching-layer failover discarded; no duplicate ExecutionReports | `DuplicateEventFilter.accept()` check in `ExecutionReportBuilder.build()`; `session.event.duplicate.total` counter |

---

## Concurrency Notes

**`recoveryComplete` flag:** `volatile boolean` in `MarketAcceptor`. Written once by the `market-app` startup orchestrator thread after Phase 4 completes; read by QFJ acceptor threads in `onLogon()`. Volatile write provides happens-before guarantee: all catch-up writes to the QFJ `FileStore` and `OrderContextStore` are visible to any session thread that observes `recoveryComplete = true`.

**`quiescenceWaiting` flag:** `volatile boolean` in `MarketAcceptor`. Written by the operator signal handler; read by QFJ acceptor threads in `onLogon()`.

**`DuplicateEventFilter`:** One instance per session thread (no sharing). Plain `long[]` array — no synchronisation. Owned exclusively by the session thread that drains the SPSC queues for that session. `EventLogCatchUpReader` writes to `lastProcessedEventSeqNo` before the FIX acceptor opens (and therefore before any session thread accesses the filter), so no race exists at startup.

**`SessionEventLogWatermark`:** Written by the session thread during live operation (after each event batch drain). Written by the shutdown hook thread at graceful shutdown. Written by `EventLogCatchUpReader` (recovery thread) at end of catch-up. These three writes never overlap in time: catch-up write happens before the acceptor opens (no session threads yet); live-operation writes happen during normal operation; shutdown write happens after all session threads have sent `Logout` and their connections are closed. Single-threaded writes at each phase — no race.

**`QuiescenceMonitor` command rate sampling:** `SessionDispatcher` increments an Agrona off-heap counter (`session.quiescence.command.rate`) on each successful `Transport.send()`. The monitor reads the same counter on its dedicated thread. Agrona's volatile-safe single-writer protocol ensures the monitor sees consistent values without locks.

**`OrderContextStore.replay()` thread safety:** `replay()` is called only by the startup recovery thread, which runs before any session thread accesses the store. No synchronisation is required during replay. After `recoveryComplete` is set, `OrderContextStore` is accessed exclusively by session threads (one session thread per session; no cross-session sharing).

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 005 — FIX Session | Base FIX session mechanics (heartbeat, gap-fill, `ResendRequest`) that this feature relies on but does not re-implement. QFJ `FileStore` is Feature 005's persistence mechanism; Feature 014 uses it for catch-up replay storage. |
| Feature 008 — Cancel on Disconnect | The graceful shutdown sequence (quiescence step 1) triggers CoD for all disconnecting sessions using the existing `CancelOnDisconnectHandler`. No changes to Feature 008 classes. |
| Feature 009 — Persistence | `SessionEventLogWatermark` and `EventLogCatchUpReader` depend on the matching-layer event log Chronicle Queue infrastructure defined in Feature 009. The 104-byte `OrderContextStore` record format and the `RecoveryHealthIndicator` contract are specified in Feature 009. The `RECOVERY_FENCE` event handling during catch-up is defined in Feature 009 Rule P-19. |
| Feature 012 — Matching HA | The matching layer's `RecoveryHealthIndicator` (matching-scoped) must reach `RECOVERED` before Phase 4 catch-up begins (AC-SL-17). Feature 012 defines the `RecoveryHealthIndicator` contract and the etcd lease mechanism that determines which matching process is primary; Feature 014 consumes the health indicator but does not depend on lease internals. |
| Feature 021 — Operator Admin API | The operator signal that initiates quiescence-waiting mode is delivered via Feature 021's admin interface. Feature 014 defines the receiving end (`MarketAcceptor.quiescenceWaiting` flag); Feature 021 specifies the command type and transport. Feature 014 can be implemented without Feature 021 by using a JVM shutdown hook or a test-only `QuiescenceMonitor.startQuiescenceWaiting()` method. |
