# Feature Implementation Design: 009 — Persistence and Crash Recovery

> Source: docs/system-design/features/009/ (system-design files not yet present; design derived from architecture.md §3.7–3.8, domain-model.md §CommandLog/EventLog/Snapshot/Watermark, ADR 005, and cross-references in serialization.md and existing module designs)
> Status: Design complete

---

## Summary

Feature 009 adds durable persistence to the matching and session layers for Topology B/C deployments. In Topology A (single-process), the system remains fully in-memory and this feature is inactive. The persistence model is write-ahead: the sequencer appends every `SequencedCommand` to the command log before the matching layer receives it, and the matching layer appends every produced `MatchingEvent` to the event log after processing. Periodic order book snapshots bound worst-case replay time on restart. The session layer persists the `OrderContextStore` as an append log and catches up on matching events after restart. On crash recovery, the matching layer loads the latest snapshot per instrument, replays all subsequent sequencer log entries not yet applied (skipping already-applied entries via idempotency guard), rebuilds the order book exactly, and signals recovery complete before the session layer accepts new Logon requests.

All classes that implement this feature already exist in the module designs (market-matching, market-sequencer, market-session, market-app) because the persistence architecture was woven into the system design from the beginning. This document specifies exactly which classes participate, how they interact during the two main lifecycle scenarios (crash recovery and periodic snapshot), and what configuration governs the feature's activation.

---

## As Implemented (T-0210)

> The recovery and snapshot design below (Scenarios 1–2, the per-instrument snapshot format,
> `SnapshotWriter` / `SnapshotLoader` / `WatermarkStore`) is superseded. See
> `docs/tech-design/cross-cutting/persistence.md` §2 "Venue Snapshot" and §4 "Recovery" for the
> implemented design:
>
> - **Recovery** (`MatchingRecoveryCoordinator`): restore the newest valid **venue snapshot** — every
>   instrument's complete matching state at one command sequence number `S`, plus the bustable-fill
>   index — then replay the command log from `S + 1`; with no snapshot, replay the whole log. There is
>   no matching-layer watermark: the old one skipped commands without restoring state and lost resting
>   orders after 64 commands.
> - **Snapshots** (`VenueSnapshotter`, `VenueSnapshots`, `VenueSnapshotStore`): taken on the matching
>   thread between command batches every `snapshot-interval-seconds`, written off-thread to
>   `venue-{seqNo}.snap` with a CRC32 trailer; the newest two are kept.
> - **Equivalence**: restoring a snapshot and replaying the rest gives state byte-identical to a full
>   replay, at every cut point of a scenario covering books, icebergs, stops, AON, pegs (active and
>   dormant), auctions and busts (`VenueSnapshotEquivalenceTest`); restart system test
>   `RecoveryRestoresBooksSystemTest`.
> - **A command logged and not (fully) applied at a stop** (T-0404): each event-log record carries
>   the command that wrote it and its index (`CommandEventStamp`, implemented by `EventLogWriter`;
>   `MatchingInstruments.dispatch` brackets each command). Recovery reads the tail back
>   (`EventLogWriter.scanTail`), replays silently up to the last command with records, then writes
>   the rest of that command's events (`recoverCommand`, the first `k` dropped and the `k`-th checked)
>   and every later command's, then the fence, in the full layout, naming the last command applied.
>   There is no orphan range: the "Orphan Events" and "RECOVERY_FENCE sentinel" text below is
>   superseded. See the cross-cutting persistence design §4.

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-sequencer` | Existing classes active | `SequencerLogWriter`, `SequenceNumberStore` — always-active in Topology B/C; no-op in Topology A (`EmbeddedSequencer`) |
| `market-matching` | Existing classes conditionally active | `EventLogWriter`, `WatermarkStore`, `SnapshotWriter`, `SnapshotLoader`, `SequencerLogReplayer` activated when `market.persistence.enabled=true`; `InstrumentProcessor` carries `lastAppliedSeqNo` and `eventLogSafePosition` |
| `market-session` | Existing classes conditionally active | `OrderContextStore` (Chronicle Queue append log in Topology B/C), `SessionEventLogWatermark`, `EventLogCatchUpReader`, `DuplicateEventFilter` activated by persistence |
| `market-transport` | No change | `SequencerLogTransport` (already designed); used by both `SequencerLogReplayer` and the live-tailing matching thread |
| `market-app` | Existing `PersistenceConfiguration` active | `SnapshotScheduler`, `RecoveryHealthIndicator`, `PersistenceConfiguration` wired when `market.persistence.enabled=true` |

---

## SBE Wire Format Changes

No new SBE templates are introduced by this feature. All required wire fields are already defined.

### Existing fields used for persistence:

| Message | Field | Offset | Type | Persistence Role |
|---------|-------|--------|------|-----------------|
| `MatchingEvent` (templateId=2) | `eventSeqNo` | 42 | int64 | Chronicle Queue index assigned by `EventLogWriter` immediately after the Chronicle Queue append; monotonically increasing per shard; 0 in Topology A. Used by `DuplicateEventFilter` to discard duplicate events after matching-layer unplanned failover. |

### Snapshot binary format (not SBE-encoded; custom fixed layout):

The snapshot file is a custom binary format written by `SnapshotWriter` using a pre-allocated `UnsafeBuffer`. It is not a wire-protocol message — it is a file-system artifact read only on startup by `SnapshotLoader`. Format:

```
Header (12 bytes):
  instrumentId    int32  (4 bytes)
  logPosition     int64  (8 bytes) — sequencer log position at snapshot time

Order book section:
  bidCount        int32  (4 bytes)
  [bidCount entries: orderId int64, price int64, quantity int64, entryNanos int64 = 32 bytes each]
  askCount        int32  (4 bytes)
  [askCount entries: same layout as bids]

Stop list section:
  stopCount       int32  (4 bytes)
  [stopCount entries: orderId int64, stopPrice int64, orderType int32, limitPrice int64,
                      side int32, quantity int64, accountId int32, firmId int32,
                      sessionId int32, state int32, entryNanos int64 = 68 bytes each]

Trailer:
  crc32           int32  (4 bytes) — CRC32 over the entire file body above
```

File naming: `snapshot-{instrumentId}-{logPosition}.snap` in `market.persistence.snapshot-dir`.

### SequencedCommand frame format (sequencer log):

Already defined in `market-sequencer` module design and `serialization.md §5.2`:

```
int64 sequenceNumber (8 bytes) + original MatchingCommand payload (144 bytes) = 152 bytes per entry
```

Written by `SequencerLogWriter` using Chronicle Queue's `WritingDocumentContext`. Read by `SequencerLogTransport` (live tailing) and `SequencerLogReplayer` (recovery).

### RECOVERY_FENCE sentinel:

A special zero-payload Chronicle Queue entry written to the **event log** (not the command log) at startup when orphan events are detected. It is not an SBE message; it is a Chronicle Queue entry with `eventSeqNo = eventLogTailIndex` at the moment it is written. The `AuditEventConsumer` skips all event log entries between `eventLogSafePosition` and the `RECOVERY_FENCE` index during catch-up. This bounds the orphan range from any partial execution at crash time. See Rule P-19 in the architecture notes.

---

## New Classes

No new classes are introduced. All persistence classes are already named in the existing module designs. This section describes them collectively as the persistence subsystem.

---

## Modified Classes

### `InstrumentProcessor` (`com.soliscode.market.matching`)

**Modifications required by Feature 009:**

1. **`lastAppliedSeqNo` field** — already present in the existing design; persisted to `WatermarkStore` after each batch of commands. At startup, loaded from `WatermarkStore` via `SnapshotLoader`/`SequencerLogReplayer`.

2. **Idempotency guard** — the first step of `processCommand(seqNo, command)` skips execution if `seqNo <= lastAppliedSeqNo`. This prevents re-execution of already-applied commands during log replay. Already described in the existing class design.

3. **`eventLogSafePosition` field** — new field tracking the Chronicle Queue index of the last event log entry written before a crash (read from the event log tail at startup). Used to bound the orphan-event range for the audit consumer. Set once during the recovery phase (startup) and never written again during live operation.

4. **Event log write integration** — `EventLogWriter.append(event)` is called inside `routeEvent()` after the event is written to the SPSC queue, but only in Topology B/C (when `EventLogWriter.enabled == true`). The event's `eventSeqNo` field is populated with the Chronicle Queue index returned by the append. In Topology A, `eventSeqNo` is set to 0 and `EventLogWriter.append()` is a no-op.

5. **Watermark update** — `WatermarkStore.write(lastAppliedSeqNo)` is called periodically (every N commands, configurable) rather than per-command, to amortize file I/O. The final value is written on graceful shutdown. On crash, the watermark may lag the actual last-applied position by up to N commands; the `SequencerLogReplayer` handles this by replaying from the snapshot position and skipping commands via the idempotency guard.

### `OrderContextStore` (`com.soliscode.market.session`)

**Modification for Topology B/C:**

In Topology B/C, every `put()` and `remove()` call also appends the operation to a Chronicle Queue log (the "OrderContext log"). On restart, `EventLogCatchUpReader` rebuilds the store by replaying this log from the beginning (P-08: full rebuild; partial recovery is not acceptable). The log format is a simple key-value record:

```
op          uint8  (1=PUT, 2=REMOVE)
orderId     int64
[if PUT: serialized OrderContext fields — clOrdId (length-prefixed string), sessionId int16, ...]
```

The Chronicle Queue log is co-located with the session process. In Topology A, no log is written; `OrderContextStore` is a plain in-memory map.

### `DuplicateEventFilter` (`com.soliscode.market.session`)

Introduced as a thin wrapper around the session thread's event drain loop. Maintains a `long lastSeenEventSeqNo` per session's outbound SPSC. On each event received:

- If `eventSeqNo == 0` (Topology A): pass through unconditionally.
- If `eventSeqNo > lastSeenEventSeqNo`: update `lastSeenEventSeqNo`, pass through.
- If `eventSeqNo <= lastSeenEventSeqNo`: discard silently (duplicate from failover).

No allocation on the filter path. The `lastSeenEventSeqNo` is initialized from `SessionEventLogWatermark` on startup (or 0 for fresh start).

---

## Data Flow

### Scenario 1: Crash Recovery (Startup, Topology B/C)

```
Phase A — Sequencer Startup
  SequenceNumberStore.read() → last assigned seq# N (or scan Chronicle Queue log tail)
  SequencerLogWriter opens existing Chronicle Queue log
  SequencerProcessor starts with nextSequenceNumber = N + 1
  (Sequencer can accept session-layer commands immediately; new entries accumulate in the log)

Phase B — Matching Layer Recovery
  For each instrument:
    SnapshotLoader.load(instrumentId, bids, asks, stopList) → snapshotLogPosition P
  WatermarkStore.read() → lastApplied W
  effectiveReplayStart = max(P, W) + 1

  [If event log tail > snapshotLogPosition (orphan events detected)]
    eventLogSafePosition = snapshotLogPosition
    EventLogWriter appends RECOVERY_FENCE sentinel at current event log tail
    (Audit consumer will skip events between eventLogSafePosition and RECOVERY_FENCE index)

  SequencerLogReplayer.replay(effectiveReplayStart, instrumentRouter):
    For each SequencedCommand in log from effectiveReplayStart to current tail:
      if seqNo <= lastAppliedSeqNo: skip (idempotency guard, no event log write)
      else: InstrumentProcessor.processCommand(seqNo, command)
             → events NOT published to session SPSC (no clients connected)
             → events ARE appended to event log (completes the audit record)
             → WatermarkStore.write(seqNo) periodically

  Recovery complete → RecoveryHealthIndicator.setStatus(UP)

Phase C — Session Layer Recovery
  EventLogCatchUpReader.run():
    Read SessionEventLogWatermark → lastProcessedEventLogPosition E
    Tail matching-layer event log from E to current tail
    For each MatchingEvent: ExecutionReportBuilder.build() → store in QFJ message store
    Advance SessionEventLogWatermark to current tail

  DuplicateEventFilter per session: initialize lastSeenEventSeqNo from SessionEventLogWatermark

  RecoveryHealthIndicator UP → MarketAcceptor begins accepting Logon requests
```

### Scenario 2: Periodic Snapshot (Live Operation, Topology B/C)

```
SnapshotScheduler fires (every market.persistence.snapshot-interval-seconds, default 300)
  → publishes a synthetic SnapshotTrigger control message to the matching-layer MPSC queue

InstrumentProcessor dequeues SnapshotTrigger:
  [if snapshotReady == true (I/O thread still busy)]
    skip, increment matching.snapshot.skips.total
    if consecutive skips > market.persistence.snapshot-max-consecutive-skips: log WARN
    return (no matching work delayed)

  [else]
    snapshotSeqNo = current sequencer log position (via SequencerLogTransport.currentIndex())
    for each instrument on this thread:
      SnapshotWriter.serialize(instrumentId, snapshotSeqNo, bids, asks, stopList)
      → writes into pre-allocated UnsafeBuffer (one per instrument, sized at startup)
    set volatile snapshotReady = true

Background I/O thread (part of SnapshotScheduler or dedicated) polls snapshotReady:
  [when true]
    for each instrument:
      write UnsafeBuffer to temp file: snapshot-{instrumentId}-{snapshotSeqNo}.snap.tmp
      append CRC32 trailer
      atomic rename .tmp → .snap
    clear snapshotReady
    notify log-trimming job: sequencer log segments ending before snapshotSeqNo eligible for deletion
    record matching.snapshot.io.ns counter
```

### Scenario 3: Normal Operation Event Log Write

```
InstrumentProcessor.processCommand(seqNo, command):
  [hot path, allocation-free zone]
  OrderManager.process(command, engine)
    → produces List<MatchingEvent> (pre-allocated POJO instances)

  for each MatchingEvent event:
    [if EventLogWriter.enabled]
      long chronicleIndex = eventLogWriter.append(event)
      event.setEventSeqNo(chronicleIndex)  // populate before SPSC write

    sessionSpscQueue.offer(event)  // DuplicateEventFilter reads eventSeqNo on session thread

  WatermarkStore.write(seqNo)  // periodic, not per-command
  lastAppliedSeqNo = seqNo
```

### Scenario 4: Session Layer Outbound Event Processing with Deduplication

```
Session thread drain loop (per session):
  MatchingEvent event = sessionSpscQueue.poll()
  if event == null: return

  [DuplicateEventFilter]
  long incomingSeqNo = event.eventSeqNo()
  if incomingSeqNo != 0 && incomingSeqNo <= lastSeenEventSeqNo:
    discard (duplicate from unplanned failover)
    continue
  lastSeenEventSeqNo = incomingSeqNo

  ExecutionReportBuilder.build(event, orderContextStore.get(event.orderId()))
  → send FIX ExecutionReport to FIX client
  → update SessionEventLogWatermark periodically
```

---

## Configuration

All configuration is injected by `market-app`. Persistence classes contain no `@ConfigurationProperties` references.

| Config Key | Type | Default | Description |
|------------|------|---------|-------------|
| `market.persistence.enabled` | boolean | `false` | Master switch; activates `PersistenceConfiguration`, `SnapshotScheduler`, all Chronicle Queue usage. Must be `false` in Topology A (validated at startup) |
| `market.persistence.snapshot-interval-seconds` | int | `300` | Interval between `SnapshotScheduler` fires; governs worst-case replay time on recovery |
| `market.persistence.snapshot-dir` | string | `./data/snapshots` | Filesystem directory for snapshot files; one file per instrument per snapshot cycle |
| `market.persistence.snapshot-max-consecutive-skips` | int | `5` | Warn threshold for consecutive snapshot skips due to I/O thread busy |
| `market.persistence.watermark-file` | string | `./data/watermark` | Path to `WatermarkStore` metadata file |
| `market.persistence.watermark-write-interval` | int | `100` | Watermark written every N commands (amortizes file I/O; accepted recovery lag = N commands) |
| `market.persistence.event-log-path` | string | `./data/events/shard-{N}` | Directory for the matching-layer event log (Chronicle Queue); one per shard |
| `market.persistence.event-log-retention-hours` | int | `168` (7 days) | Event log segments older than this are eligible for deletion by the audit consumer watermark |
| `market.sequencer.log-path` | string | `./data/sequencer/shard-{N}` | Chronicle Queue directory for the command log; one per sequencer shard; owned by sequencer |
| `market.sequencer.metadata-path` | string | `./data/sequencer/shard-{N}/seq.meta` | `SequenceNumberStore` metadata file path |
| `market.session.store-type` | enum | `FILE` | `FILE` activates Chronicle Queue log for `OrderContextStore`; `MEMORY` keeps it in-memory (suitable for Topology A only) |
| `market.session.store-path` | string | `./data/sessions` | Directory for the Chronicle Queue `OrderContextStore` log |

**Startup validation rules (enforced by `MarketConfigValidator`):**

| Condition | Error |
|-----------|-------|
| `market.persistence.enabled=true` and `market.topology=SINGLE_PROCESS` | `"Persistence must not be enabled in Topology A (single-process is in-memory only)"` |
| `market.persistence.enabled=true` and `market.persistence.snapshot-dir` absent | `"market.persistence.snapshot-dir is required when persistence is enabled"` |
| `market.persistence.enabled=true` and `market.persistence.watermark-file` absent | `"market.persistence.watermark-file is required when persistence is enabled"` |
| `market.persistence.enabled=true` and `market.persistence.event-log-path` absent | `"market.persistence.event-log-path is required when persistence is enabled"` |
| `market.persistence.watermark-write-interval < 1` | `"watermark-write-interval must be >= 1"` |

---

## Error Handling

### Chronicle Queue Append Failure (Sequencer)

If `SequencerLogWriter.append()` throws (disk full, I/O error), the sequencer logs FATAL and terminates immediately. Continuing would silently skip sequence numbers, violating the total-order guarantee. The session layer detects the TCP disconnect and rejects in-flight commands; the client must resubmit. This is the correctness-over-availability decision documented in ADR 010.

### Chronicle Queue Append Failure (Event Log)

If `EventLogWriter.append()` throws on the matching thread, the matching thread logs FATAL and terminates. Events must be durably written before they are published to the SPSC queue; writing to the SPSC without writing to the event log would create an unrecoverable audit gap.

### Snapshot File Corruption (on Load)

`SnapshotLoader` reads the CRC32 trailer and validates it against the file body. On mismatch, the snapshot is logged as corrupt and discarded. If no valid snapshot exists for an instrument, `SnapshotLoader` returns `logPosition = 0` and the `SequencerLogReplayer` replays the entire command log from the beginning. This is safe but slow; operators should monitor snapshot CRC failures via the `matching.snapshot.crc-failures.total` counter.

### Watermark File Absent or Corrupt

`WatermarkStore.read()` returns 0 if the file does not exist. If the file exists but cannot be parsed (corrupt), it logs WARN, discards the file, and returns 0. Recovery proceeds from the snapshot position with full idempotency guard protection. No crash occurs.

### Partial Recovery / Incomplete OrderContextStore

If `EventLogCatchUpReader` fails mid-replay (I/O error, corrupt log), or the `OrderContextStore` Chronicle Queue log is truncated, the session layer logs FATAL and halts. Partial recovery is not acceptable (P-08): an incomplete `OrderContextStore` would break clOrdId uniqueness checks, `pendingReplace` tracking, and CoD cancel accounting.

### Orphan Events in Event Log

*(Superseded by T-0404: there are no orphan events. A command's events written before a stop are kept, and recovery writes only the rest; see "As Implemented" above.)*

---

## Acceptance Criteria Mapping

| Success Criterion | AC | Implementation |
|------------------|----|----------------|
| After a simulated matching-layer crash and restart, all pre-crash resting orders are present in the recovered order book with correct prices, quantities, and time priority | SC-11 | `SnapshotLoader` restores order book and stop list; `SequencerLogReplayer` re-applies any commands received after the snapshot; `InstrumentProcessor` idempotency guard (seqNo <= lastAppliedSeqNo) prevents double-application |
| A command that was logged but not yet processed at crash time is applied exactly once after recovery (no duplicate fills, no lost orders) | SC-12 | `SequencerLogReplayer` replays from `max(snapshotPosition, watermarkPosition) + 1`; idempotency guard skips already-applied commands; commands with seqNo > lastApplied are applied exactly once |
| After a snapshot is written and pre-snapshot log segments are trimmed, recovery loads only the snapshot and replays only post-snapshot commands | SC-13 | `SnapshotLoader` records the `logPosition` in the snapshot header; `SequencerLogReplayer` opens the Chronicle Queue at that position; `SnapshotScheduler` notifies the log-trimming job that segments ending before `snapshotSeqNo` are deletable |

---

## Concurrency Notes

### Matching Thread vs. Background I/O Thread (Snapshot)

The two-phase snapshot design (serialize on matching thread, flush on I/O thread) uses a single `volatile boolean snapshotReady` flag as the memory-model barrier. The matching thread writes all snapshot buffers then sets `volatile snapshotReady = true`. The Java Memory Model guarantees the I/O thread sees all buffer writes that happened-before the volatile store. No locks or CAS are required — there is exactly one writer (matching thread) and one reader (I/O thread). See architecture.md §3.8.

### Event Log Writer vs. SPSC Queue

`EventLogWriter.append()` is called by the matching thread before writing the event to the session SPSC queue. This ordering ensures the event is durable before it is visible to the session thread. The session thread's `DuplicateEventFilter` reads `eventSeqNo` after the event arrives on the SPSC, so the Chronicle Queue index is always available when the filter evaluates it. There is no race: the matching thread always writes the event log entry before enqueuing the reference.

### Watermark Write Interval

`WatermarkStore.write()` is called only from the matching thread, which is single-threaded per instrument. No synchronization is needed. The write uses temp-file atomic rename (POSIX `rename(2)`) for crash safety: a partially-written watermark file is never visible to readers. In the event of a crash between the last watermark write and the crash, recovery replays the gap using the idempotency guard.

### Session Layer Recovery (EventLogCatchUpReader)

`EventLogCatchUpReader` runs on a dedicated recovery thread at startup, before the QFJ acceptor opens. It accesses `OrderContextStore` and the QFJ message store exclusively — no session threads are active. There is no concurrent access during catch-up; no synchronization is needed on the recovery thread.

### DuplicateEventFilter Thread Ownership

Each `DuplicateEventFilter` instance is owned by exactly one session thread's drain loop (one per active session SPSC). It is never accessed from any other thread. `lastSeenEventSeqNo` is a plain `long` field — no volatile or atomic needed.

### Chronicle Queue: Single Writer per Log

The command log has exactly one writer: `SequencerProcessor` (or `SequencerLogWriter`). The event log has exactly one writer per shard: the matching thread (via `EventLogWriter`). The `OrderContextStore` log has exactly one writer: the session thread. Multiple Chronicle Queue tailers can read each log concurrently without coordination (Chronicle Queue's memory-mapped guarantee). This single-writer invariant is enforced structurally: no other component holds a reference to an `ExcerptAppender` for these logs.

---

## Dependencies on Other Features

| Feature | Dependency |
|---------|-----------|
| Feature 001 (CLOB Matching Engine) | `InstrumentProcessor`, `OrderManager`, `ClobMatchingEngine`, `OrderBook`, `StopList`, `SnapshotWriter`, `SnapshotLoader` all depend on data structures established by Feature 001. Persistence is layered on top; it does not change matching semantics. |
| Feature 012 (Matching Layer HA) | The warm-standby model in Feature 012 relies directly on the command log written here — the standby tails the same Chronicle Queue log. The `TRIGGERED_PENDING` stop state and lease-gated event routing are HA mechanisms that interact with the event log writer (the standby suppresses event log writes until it holds the lease). |
| Feature 014 (Session Layer Recovery / Duplicate Event Filter) | `DuplicateEventFilter`, `SessionEventLogWatermark`, and `EventLogCatchUpReader` address the session layer's recovery scenario. Feature 014 specifies `eventSeqNo` semantics in the `MatchingEvent` SBE message. This feature (009) defines `EventLogWriter` which populates that field. |
| Feature 008 (Cancel-on-Disconnect) | CoD generates `CancelAll` commands that are logged by the sequencer and replayed on recovery. The `PendingCancelAllRegistry` prevents Logon until in-flight CoD CancelAll commands are confirmed resolved — this interacts with the recovery gate (`RecoveryHealthIndicator`). |
| Feature 021 (Admin API) | The admin API's `live-reload` for config updates interacts with the quiescence monitor; quiescence must wait for in-flight snapshots to complete before signalling ready. No structural dependency; ordering constraint only. |
