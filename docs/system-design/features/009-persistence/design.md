# Feature 009 — Persistence and Crash Recovery: Design

## Summary

Persistence is active only in Topology B (multi-process, single machine) and Topology C (multi-machine). Topology A is fully in-memory; all persistence calls are no-ops. The persistence mechanism is Chronicle Queue (memory-mapped append-only file) for all four durable log use cases, plus per-instrument binary snapshot files for bounded recovery time. Recovery is full-correctness for both the matching layer and the session layer -- partial recovery is not acceptable (P-08).

## Scope

**In scope:**
- Chronicle Queue configuration: fsync policy, segment sizing, and failure-mode policy per use case
- Latency budget for Chronicle Queue writes vs. the 1 ms round-trip NFR (N-01)
- Topology A no-op confirmation
- Command log and event log lifecycle (segment creation, retention, deletion eligibility)
- Session layer OrderContext log format and lifecycle
- Snapshot file format, naming convention, and trigger
- Recovery orchestration, sequencing, and `RecoveryHealthIndicator` integration

**Out of scope:**
- Warm standby (lease acquisition, `TRIGGERED_PENDING` promotion) -- see [../012-matching-ha/requirements.md](../012-matching-ha/requirements.md)
- Session layer HA (rolling updates, Logon gating) -- see [../014-session-ha/requirements.md](../014-session-ha/requirements.md)
- Audit consumer watermark design -- see architecture.md S3.13

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| fsync per write | No -- OS page-cache only | Process-restart durability (the primary concern) does not require fsync; hardware crash durability is an infrastructure concern; fsync per write is incompatible with the 1 ms latency NFR |
| Roll cycle | `DAILY` for all logs | Manageable file sizes; simple filename-based retention; aligns with `audit-log-retention-days` granularity |
| Append failure on durable logs | FATAL + process exit | A gap in the command log, event log, or OrderContext log violates full-correctness requirements; silent continuation risks data corruption that is harder to detect than a clean crash |
| Append failure on BookChanged log | WARN + drop + counter | BookChanged is derived; market data consumer re-derives from the event log on restart; dropping events under disk pressure is safe |
| Snapshot trigger | Matching-thread control message | Ensures consistent book state at snapshot time without introducing a separate pause mechanism; adds negligible latency to the triggering message |
| Snapshot consistency mechanism | Two-phase split: matching thread serializes into pre-allocated UnsafeBuffer (< 10 µs), background I/O thread flushes to disk | Single-threaded ownership means serialization requires no locks or copy-on-write; separating file I/O (1–10 ms) from serialization (< 10 µs) keeps multi-millisecond pauses off the matching thread; industry standard approach (CME Globex, LMAX) |
| Snapshot naming | `{instrumentId}_{seqNo}.snap` | Enables `SnapshotLoader` to find the latest valid snapshot per instrument by scanning filenames without opening files |
| Event dedup on SPSC hot path | Embed `eventSeqNo` (Chronicle Queue index) in every `MatchingEvent`; session layer tracks `lastProcessedEventSeqNo` per shard in memory; discard any event with `eventSeqNo <= lastProcessed` | After unplanned failover, the new primary (former standby) re-produces events the old primary already delivered; the in-memory check costs one integer comparison per event and requires no I/O; restart dedup is handled separately by `SessionEventLogWatermark` and event log catch-up |
| N-01 applicability to Topology B/C | N-01 is specified for Topology A (loopback, single process) | Topology B/C adds IPC transport hops and Chronicle Queue writes; the expected p99 remains well under 1 ms on loopback for Topology B but is not the target topology for the NFR |

## Implementation Approach

### Chronicle Queue Configuration

#### fsync Policy

All four Chronicle Queue use cases in this system use **OS page-cache backing only -- no explicit `fsync` per write**. Chronicle Queue's memory-mapped I/O lets the OS page cache absorb writes and flush asynchronously; this is sufficient because:

1. **Process crashes (the only crash scenario this system handles) do not affect the page cache.** The OS kernel preserves dirty pages across process termination; on restart, all written data is available from the mapped file.
2. **Hardware/power-failure durability is provided by infrastructure** (redundant disks, battery-backed DRAM controllers, RAID), not by application-level fsync.
3. **fsync per write is incompatible with the 1 ms latency NFR.** An NVMe fsync takes 50-200 us on commodity hardware; applying it on the critical path would consume the entire latency budget.

Per-use-case policy:

| Chronicle Queue use | Who writes | fsync policy | Rationale |
|---------------------|------------|-------------|-----------|
| Sequencer command log | Sequencer thread | None (OS page-cache) | Process-restart durability only; hardware crash handled by infrastructure |
| Matching event log | Matching thread (via `EventLogWriter`) | None (OS page-cache) | Same; audit consumer tails independently with its own watermark |
| Session OrderContext log | Session threads (via `OrderContextStore`) | None (OS page-cache) | Same |
| BookChanged event log (Topology B only) | Matching thread (via `BookChangedLogWriter`) | None (OS page-cache) | Derived data -- market data consumer can re-derive from the event log if the BookChanged log is lost |

#### Segment Sizing

All Chronicle Queue logs use `RollCycle.DAILY` (one segment file per calendar day, UTC). This gives manageable file sizes and simple filename-based retention management.

| Log | Estimated entry size | Estimated daily volume (10k orders/s) |
|-----|---------------------|--------------------------------------|
| Sequencer command log | 64 bytes (SBE + sequence header) | ~55 GB at max throughput (capped by `max-resting-orders`) |
| Matching event log | 128 bytes (SBE `MatchingEvent`) | ~55 GB at max throughput |
| Session OrderContext log | 256 bytes (variable) | ~1 GB typical |
| BookChanged event log | 512 bytes (variable depth) | ~500 MB typical |

`SingleChronicleQueueBuilder` default block size (64 MB memory-mapped region) is appropriate for all four. No custom `blockSize` override is needed.

#### Failure-Mode Policy on Append Failures

A Chronicle Queue append failure (e.g. `IOException`, disk full) must be treated as a fatal event for any log whose loss would violate correctness. The policy by use case:

| Chronicle Queue use | Failure policy | Reason |
|---------------------|----------------|--------|
| Sequencer command log | Log `FATAL`, terminate sequencer process | Cannot guarantee ordering or durability of subsequent commands; continuing silently would corrupt the command log |
| Matching event log | Log `FATAL`, terminate matching process | Event log is the audit record and recovery source; a gap is unacceptable |
| Session OrderContext log | Log `FATAL`, terminate session process | P-08 requires full OrderContextStore reconstruction; a gap makes this impossible |
| BookChanged event log | Log `WARN`, drop the event, increment `bookChangedDropped` counter, continue | Derived data; market data consumer re-derives from the event log on restart; dropping events under disk pressure does not violate correctness |

**Implementation note:** `InstrumentProcessor` wraps the `EventLogWriter.append()` call. If it throws, `InstrumentProcessor` catches, logs at FATAL, and re-throws, causing the matching thread to exit. `SequencerLogTransport.append()` and `OrderContextStore.append()` follow the same pattern in their respective threads.

### Latency Budget vs. N-01 NFR

N-01 requires an order-to-execution-report round trip of <= 1 ms on loopback under moderate load.

**Topology A:** Chronicle Queue is not used. No persistence latency. N-01 is the target topology.

**Topology B/C:** The critical path in Topology B/C includes two Chronicle Queue appends on the sequencer thread (one for the command log) and one on the matching thread (one for the event log). Expected latency contributions:

| Operation | Expected p99 latency (OS page-cache, NVMe, loopback) |
|-----------|------------------------------------------------------|
| Chronicle Queue append -- sequencer command log | 1-5 us |
| IPC transport (shared-memory, Topology B) | 2-10 us |
| Matching thread processing + CLOB engine | 10-50 us |
| Chronicle Queue append -- matching event log | 1-5 us |
| IPC transport (event back to session, Topology B) | 2-10 us |
| Session thread `ExecutionReport` encoding + FIX send | 5-20 us |
| **Total estimated p99** | **~20-100 us** |

The N-01 1 ms target is achievable in Topology B under moderate load. At peak throughput (approaching 10,000 orders/s), the Chronicle Queue appends remain sub-10 us p99 due to OS page-cache batching; the dominant latency contributors are the matching engine sweep and FIX message encoding. Topology C (multi-machine) adds network round-trip time and is not subject to the same loopback NFR.

### Topology A: Persistence No-Op

In Topology A (`market.topology=single-process`):

- `EventLogWriter` is replaced by a `NoOpEventLogWriter` (null object pattern; no Chronicle Queue opened)
- `SequencerLogTransport` is replaced by `InProcessSequencerTransport` (no log file)
- `OrderContextStore` does not open a Chronicle Queue log
- `WatermarkStore` is replaced by an in-memory counter
- `SnapshotWriter`, `SnapshotIoThread`, and `SnapshotLoader` are not instantiated; per-instrument pre-allocated snapshot buffers are not allocated

No persistence-related configuration keys are required in Topology A. If any are present they are ignored. The `RecoveryHealthIndicator` reports `UP` immediately in Topology A (no recovery steps to complete).

### Command Log and Event Log Lifecycle

**Command log** (owned by sequencer):

- Location: `market.persistence.command-log-dir`
- File naming: `{command-log-dir}/{yyyyMMdd}.cq4` (Chronicle Queue DAILY roll)
- Segment deletion eligibility: a segment whose end sequence number is <= the latest confirmed snapshot's recorded sequence position is eligible for deletion; the sequencer calls `StoreFileListener.onReleased()` to delete eligible segments after each new snapshot notification
- Retention floor: at least two days of segments are kept regardless of snapshot age. This two-day floor is the explicit standby protection guard: it is chosen to exceed the maximum expected standby recovery time (snapshot load + command log replay), ensuring a standby that starts cold can always replay without needing the snapshot. It also allows recovery without the snapshot if the snapshot file is corrupt.

**Event log** (owned by matching layer):

- Location: `market.persistence.event-log-dir`
- File naming: `{event-log-dir}/{yyyyMMdd}.cq4`
- Retention: `market.persistence.audit-log-retention-days` (independent of snapshot age; the audit consumer may tail segments long after they are no longer needed for recovery)
- Segment deletion: governed by Rule P-07a — a segment is eligible for deletion only when **both** its age exceeds `audit-log-retention-days` **and** the audit consumer watermark has advanced past its end position. If only the age condition is met, the log-trimming job emits `WARN` and skips deletion. If the age condition has been met for more than `market.persistence.audit-offline-max-hours` without the watermark advancing, the log-trimmer emits `FATAL` and exits — a regulatory record-keeping gap must never be created silently (P-07a).

### Topology C: Event Log Relay

In Topology C (multi-machine), the matching layer's event log files are local to the matching host. Session and audit consumers on remote hosts cannot open those files directly. The `EventLogRelayServer` mediates access (Rule P-18).

**Server side (`EventLogRelayServer`, runs on the matching layer host):**

```
EventLogRelayServer:
    bind TCP on market.persistence.event-log-relay.port
    for each accepted connection:
        read handshake: (shardId: int, startPosition: long)
        open ChronicleQueueTailer at startPosition for shardId
        loop:
            entry = tailer.readEntry()
            if entry != null:
                write length-prefixed SBE-encoded MatchingEvent to socket
            else:
                park briefly (< 1 ms) and retry
        on client disconnect: close tailer, free connection
```

The server is stateless — each connection is independent. Multiple consumers (multiple session layer instances, audit consumer) may connect simultaneously; each gets its own tailer at its own position. The server thread is a standard `Runnable` managed by the matching layer's `ApplicationContext`; it starts on application startup in Topology C and is a no-op in Topology B.

**Client side (`EventLogRelayTransport`, used by session and audit consumers in Topology C):**

```
EventLogRelayTransport implements EventLogTailer:
    connect to (event-log-relay.host, event-log-relay.port)
    send handshake: (shardId, watermarkPosition)
    loop:
        read length-prefixed entry from socket
        decode SBE MatchingEvent
        deliver to consumer (ExecutionReportBuilder or AuditEventConsumer)
    on disconnect: reconnect with exponential backoff, re-send watermark
```

`EventLogRelayTransport` implements the same `EventLogTailer` interface as the local `ChronicleQueueTailer` wrapper. Consumer code (`ExecutionReportBuilder`, `AuditEventConsumer`) is unaware of the topology — the correct implementation is injected by `market-app` based on `market.topology`.

**Topology selection (injected by `market-app`):**

| `market.topology` | Event log tailer used |
|-------------------|-----------------------|
| `single-process` | No-op (Topology A; event log not used) |
| `multi-process-single-machine` | Local `ChronicleQueueTailer` (Topology B) |
| `multi-machine` | `EventLogRelayTransport` (Topology C; relay required) |

**Design rationale:** point-to-point TCP was chosen over Aeron MDC multicast because catch-up replay is inherently per-consumer positioned — each consumer has a different watermark value as its start position. Multicast cannot serve different consumers from different historical positions simultaneously. A future version could replace the TCP relay with Aeron Archive, which natively supports per-subscriber replay from any position while using the same Aeron transport already in use for live event delivery in Topology C.

### Session Layer OrderContext Log

**Format**: each `OrderContextStore` update appended as a fixed-length binary record:

| Field | Type | Size |
|-------|------|------|
| `orderId` | `long` | 8 bytes |
| `sessionId` | `short` | 2 bytes |
| `clOrdId` | UTF-8, null-padded | 32 bytes |
| `origClOrdId` | UTF-8, null-padded | 32 bytes |
| `side` | `byte` | 1 byte |
| `ordStatus` | `byte` | 1 byte |
| `pendingReplace` | `boolean` | 1 byte |
| `leavesQty` | `long` | 8 bytes |
| `cumQty` | `long` | 8 bytes |
| `price` | `long` | 8 bytes |
| `eventType` | `byte` (NEW / UPDATE / TERMINAL) | 1 byte |
| *padding* | | 2 bytes |
| **Total** | | **104 bytes** |

**Location:** `market.persistence.session-log-dir`

**Replay:** on restart, `OrderContextStore` replays all entries from the beginning of the log. TERMINAL entries mark orders that can be removed from the live map (they are retained in the secondary `clOrdId -> orderId` index for D-1 duplicate detection). Replay is single-threaded; Logon requests are gated until replay completes (see `RecoveryHealthIndicator`).

### OrderContext Log Compaction

Without compaction, the Chronicle Queue append log grows without bound. Replay time grows proportionally — from seconds on day 1 to minutes or hours over months. Compaction is achieved by periodically writing an `OrderContextSnapshot` file and deleting log segments that predate it. On next restart, replay begins from the snapshot, not the beginning of the log.

**Trigger mechanism — selected by whether a scheduled close is configured:**

| Market type | Condition | Trigger |
|-------------|-----------|---------|
| Scheduled hours (`market.pre-trade.trading-hours.close` is set) | Option A — EOD truncation | `TradingScheduler` fires after all EOD `CancelAll` processing completes and all TERMINAL events are confirmed |
| 24/7 market (no `trading-hours.close`) | Option B — periodic interval | Background timer at `market.session.order-context.snapshot-interval-seconds` (default: 3600 s) |

**Option A — EOD truncation (scheduled markets):**

At market close, after `TradingScheduler` has sent `CancelAll` for all sessions and all resulting TERMINAL events are confirmed, `OrderContextStore` writes a compaction snapshot containing only:
- TERMINAL entries from the last `market.session.clordid-dedup-window-hours` hours (required for D-1 `ClOrdID` duplicate detection)
- No live orders (all orders are cancelled by EOD `CancelAll` before this runs)

After writing and fsync-ing the snapshot file, all Chronicle Queue log segments are deleted. The Chronicle Queue log starts fresh for the next trading day. On next startup, replay loads the snapshot (very fast — only yesterday's terminal entries for dedup) and does not open the Chronicle Queue log at all.

**Option B — periodic snapshot (24/7 markets):**

At each interval, `OrderContextStore` writes a full compaction snapshot containing:
- All live (non-terminal) `OrderContext` entries — the complete state of all resting orders
- TERMINAL entries whose `terminalTimestamp` is within the last `market.session.clordid-dedup-window-hours` hours

After writing and fsync-ing the snapshot file, Chronicle Queue log segments whose end position is ≤ `(snapshot_log_position - D1_log_position)` become eligible for deletion, where `D1_log_position` is the log position of the oldest entry still within the D-1 dedup window. In practice: segments are safe to delete when they contain only entries that are either (a) terminal and older than the D-1 window, or (b) live orders already captured in the snapshot.

On next startup, replay loads the snapshot and replays only post-snapshot log entries, bounding replay to at most one `snapshot-interval-seconds` window of events.

**Snapshot file format:**

```
Header:
  magic        : 4 bytes  (0x4F435353 = "OCSS")
  version      : 2 bytes
  logPosition  : 8 bytes  (Chronicle Queue index at snapshot time)
  snapshotTime : 8 bytes  (epoch millis)
  entryCount   : 4 bytes

Entries (variable count):
  [same 104-byte fixed layout as append log record, repeated for each entry]

Trailer:
  crc32        : 4 bytes  (covers header + all entries)
```

**Naming convention:** `{session-log-dir}/ordercontext_{epochMillis}_{logPosition}.snap`

**On load:** `SnapshotLoader` scans `session-log-dir` for `ordercontext_*.snap` files, selects the one with the highest `logPosition`, verifies CRC32, and populates `OrderContextStore`. If the file is corrupt, the next-oldest is attempted. If no valid snapshot exists, replay begins from the start of the Chronicle Queue log (degraded mode — full replay).

**D-1 dedup window:** controlled by `market.session.clordid-dedup-window-hours` (default: 24). TERMINAL entries whose `terminalTimestamp` is older than this window are excluded from both Option A and Option B snapshots. A client attempting to reuse a `ClOrdID` from an order that terminated more than this many hours ago will not be detected as a duplicate; operators requiring strict D-2 or longer dedup must increase this value.

### Event Dedup on SPSC Hot Path

After an unplanned matching-layer failover, the new primary (former standby) was behind the crashed primary at the moment of crash. It re-applies sequencer log entries from its current position and produces `MatchingEvent`s for commands whose events the old primary had already delivered to the session layer's SPSC queues. Without a dedup guard, the session layer would receive and deliver duplicate `ExecutionReport`s to FIX clients.

**Mechanism:** every `MatchingEvent` carries an `eventSeqNo` — the Chronicle Queue index at which that event was written to the matching event log. Because Chronicle Queue assigns indices monotonically and each append is a distinct event, `eventSeqNo` is unique and increasing per shard. The session layer uses `eventSeqNo` as a high-water dedup guard:

- `EventLogWriter` sets `eventSeqNo` on each `MatchingEvent` immediately after the Chronicle Queue append, before placing the event on the per-session SPSC queue.
- In Topology A (no event log), `eventSeqNo` is set to 0; the dedup guard is disabled.
- `ExecutionReportBuilder` maintains a `long lastProcessedEventSeqNo` per matching shard in memory (a plain `long[]` indexed by shard ID, no synchronization — owned entirely by the session thread pool's event-draining path).
- On receiving any `MatchingEvent` from an SPSC queue:
  - If `event.eventSeqNo > 0` and `event.eventSeqNo <= lastProcessedEventSeqNo[shard]`: discard, increment `session.event.duplicate.total`, continue.
  - Otherwise: process normally; if `event.eventSeqNo > lastProcessedEventSeqNo[shard]`, update `lastProcessedEventSeqNo[shard] = event.eventSeqNo`.

**Hot path cost:** one integer comparison and one conditional branch per event. No allocation, no I/O, no lock. `lastProcessedEventSeqNo` is a session-thread-local value — only the session thread that owns SPSC queues for a given shard reads or writes it.

**Restart behaviour:** `lastProcessedEventSeqNo` is in-memory only and is lost on session layer crash. On restart, `SessionEventLogWatermark` determines the event log catch-up start position (SL-03 in Feature 014). After catch-up, `lastProcessedEventSeqNo[shard]` is initialised to the `eventSeqNo` of the last event processed during catch-up. This ensures the hot-path guard is correct from the first live event after restart. Note: during catch-up the session layer must handle `RECOVERY_FENCE` events (Rule P-19) by skipping the orphan range; the `RECOVERY_FENCE` event itself does not update `lastProcessedEventSeqNo`.

**Scope:** the guard applies to all event types on the SPSC path (`ExecReport`, `PriceReference`). `BookChanged` events are on the off-path queue to the market data consumer, which has its own `DepthCache` rebuild logic; they do not pass through the session thread SPSC and are not subject to this guard.

### Snapshot Design

**File format:** per-instrument binary snapshot using SBE-encoded `OrderBook` + `StopList` state.

**Naming convention:** `{snapshot-dir}/{instrumentId}_{seqNo}.snap`

- `instrumentId`: the numeric instrument identifier (long, decimal)
- `seqNo`: the sequencer log position at the moment the snapshot was taken (decimal)
- Example: `1001_000000012345678.snap`

**Trigger:** `SnapshotWriter` is triggered by `TradingScheduler` at the configured interval (`market.persistence.snapshot-interval-seconds`, default 300). The trigger is delivered as a control message enqueued on the matching thread's MPSC queue, behind any already-queued commands.

**Consistency mechanism — two-phase split (serialization on matching thread, I/O on background thread):**

All `OrderBook` and `StopList` state is owned exclusively by the matching thread; no other thread reads or writes this state during normal operation (single-threaded per-instrument ownership enforced by `InstrumentProcessor`). This ownership means no locks or copy-on-write are needed for serialization.

Snapshot work is split into two phases to keep multi-millisecond file I/O off the matching thread:

**Phase 1 — Serialization (matching thread, < 10 µs):**
When the control message reaches the head of the MPSC queue:
1. Records the current sequencer log position as `snapshotSeqNo`
2. For each instrument, writes the `OrderBook` (SBE-encoded price levels and resting orders) and `StopList` (SBE-encoded stop entries) into a per-instrument pre-allocated `UnsafeBuffer` using flyweight SBE encoders — zero allocation, pure memory writes
3. Sets `volatile boolean snapshotReady = true`
4. Records `matching.snapshot.serialize.ns` (latency counter)
5. Returns immediately to processing the next queued command

**Buffer sizing:** at startup, each per-instrument `UnsafeBuffer` is allocated once with size `order-state-pool-size × bytes-per-order-state + stop-list-pool-size × bytes-per-stop-entry + header-overhead`. An explicit override is available via `market.persistence.snapshot-buffer-bytes`. `MarketConfigValidator` verifies at startup that `snapshot-buffer-bytes >= (pool-size × bytes-per-order-state + stop-list-pool-size × bytes-per-stop-entry + header-overhead)` and refuses to start if the configured value is too small.

**Buffer overflow guard (Phase 1):** before each SBE write into the `UnsafeBuffer`, `InstrumentProcessor` checks that the write offset does not exceed `buffer.capacity()`. If the check fails, the matching process logs FATAL and exits immediately. An `UnsafeBuffer` overrun would write into adjacent heap memory, producing silent state corruption that is undetectable until a downstream consumer reads malformed data — FATAL exit is the only safe response. In practice this condition should never occur if the startup validation passes; the guard is a defence-in-depth check against pool-size configuration changes that are not reflected in `snapshot-buffer-bytes`.

**Phase 2 — File I/O (background `SnapshotIoThread`, 1–10 ms):**
`SnapshotIoThread` polls `snapshotReady`:
1. For each instrument, writes the pre-allocated `UnsafeBuffer` to `{snapshot-dir}/{instrumentId}_{snapshotSeqNo}.snap.tmp`
2. Appends a CRC32 trailer
3. Atomically renames `.tmp` → live snapshot file
4. Clears `snapshotReady = false`
5. Notifies the log-trimming job that command-log segments ending before `snapshotSeqNo` are safe to delete
6. Records `matching.snapshot.io.ns`

**Skip policy:** if `snapshotReady` is still `true` when the next trigger fires (i.e., the background thread has not finished the previous snapshot), the matching thread skips Phase 1, increments `matching.snapshot.skips.total`, and returns immediately. If consecutive skips exceed `market.persistence.snapshot-max-consecutive-skips` (default 5), a WARN is emitted via the async logger. The matching thread is never blocked.

**Shutdown:** during graceful shutdown the normal skip policy is suspended. After matching threads drain, the matching thread performs Phase 1 synchronously, then the shutdown sequence waits for `SnapshotIoThread` to complete Phase 2 before proceeding to step 10 (async log flush).

**Validity check:** on load, `SnapshotLoader` verifies a CRC32 trailer. A corrupt snapshot is skipped and the next-oldest is attempted. If no valid snapshot exists, replay begins from the start of the command log.

### Recovery Orchestration

Recovery proceeds in the following sequence on matching process startup (Topology B/C):

1. `SnapshotLoader` scans `snapshot-dir`, loads the latest valid snapshot per instrument into `OrderManager` and `ClobMatchingEngine`/`StopList`. Concurrently, `WatermarkStore` reads the two-value watermark: `(lastAppliedCommandSeqNo, eventLogSafePosition)`. The effective replay-start position is `max(snapshotSeqNo, lastAppliedCommandSeqNo) + 1`.

2. **RECOVERY_FENCE check (Rule P-19):** if the event log tail > `eventLogSafePosition`, the event log contains orphan entries from a partial execution immediately before the crash. `InstrumentProcessor` appends a `RECOVERY_FENCE` event to the event log, carrying `eventLogSafePosition`. This marks the orphan range `[eventLogSafePosition, RECOVERY_FENCE_index)` for the `AuditEventConsumer` to skip. If the event log tail == `eventLogSafePosition` (clean watermark advance — no orphans), no `RECOVERY_FENCE` is written.

3. `SequencerLogReplayer` opens a Chronicle Queue tailer at the effective replay-start position and replays commands via `InstrumentProcessor`. Commands with `seqNo <= lastAppliedCommandSeqNo` are skipped as an idempotency guard (P-02). Commands with `seqNo > lastAppliedCommandSeqNo` are re-executed and their events **are** appended to the event log (continuing from after the `RECOVERY_FENCE`), preserving a complete and contiguous audit trail. The watermark is advanced after each command completes during replay.

4. On replay completion, `InstrumentProcessor` sets `RecoveryHealthIndicator` to `RECOVERED`.

5a. **GTD Expiry Scan:** after order restoration, the recovery orchestrator scans all resting GTD orders. Any GTD order whose `ExpireTime` (tag 126) is earlier than the current wall clock time is immediately cancelled (`CancelledEvent` emitted with `Text='GTD expired during recovery'`). This scan runs before the engine accepts new commands.

5. `market-app` (Spring Boot) waits for `RecoveryHealthIndicator.isRecovered()` before opening the matching-layer transport endpoint to session threads.

For the session layer, recovery proceeds similarly:
1. `OrderContextStore` replays its Chronicle Queue log from the beginning
2. `ExecutionReportBuilder` tails the matching-layer event log from the stored `SessionEventLogWatermark` position and processes missed fill events into the QFJ message store. **Ordering constraint:** event log catch-up (this step) must not begin until the matching layer's `RecoveryHealthIndicator` reports `RECOVERED`. Starting catch-up before this signal risks stopping at an event log tail that does not yet include fills from the matching layer's in-progress recovery replay, permanently missing those fills. See Feature 014 AC-SL-17.
3. `RecoveryHealthIndicator` (session-scoped) sets `RECOVERED` when both steps complete
4. The QFJ acceptor is opened for Logon requests only after session recovery is complete

## Data Flow

```mermaid
sequenceDiagram
    participant SL as SnapshotLoader
    participant SLR as SequencerLogReplayer
    participant IP as InstrumentProcessor
    participant WM as WatermarkStore
    participant RHI as RecoveryHealthIndicator

    SL->>IP: load latest valid snapshot per instrument
    SL->>SLR: snapshot seqNo
    SLR->>WM: read two-value watermark (lastAppliedCommandSeqNo, eventLogSafePosition)
    SLR->>SLR: open tailer at max(snapshot, lastApplied) + 1
    Note over IP: if event log tail > eventLogSafePosition<br/>append RECOVERY_FENCE(safePos) to event log
    loop Replay commands
        SLR->>IP: apply command (skip if seqNo <= last-applied)
        IP->>IP: append events to event log (P-04)
        IP->>WM: update two-value watermark
    end
    SLR->>RHI: set RECOVERED
    Note over IP,RHI: GTD Expiry Scan -- cancel any GTD order<br/>whose ExpireTime is earlier than current wall clock<br/>(CancelledEvent emitted before transport opens)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Command log append failure | Log FATAL, terminate sequencer process | Cannot guarantee ordering or durability; continuing risks command log corruption |
| Event log append failure | Log FATAL, terminate matching process | Event log is the audit record and recovery source; a gap is unacceptable |
| OrderContext log append failure | Log FATAL, terminate session process | P-08 requires full reconstruction; a gap makes this impossible |
| `SessionEventLogWatermark` fsync failure | Log FATAL, terminate session process | A stale watermark causes catch-up to re-process already-delivered fills on restart, creating duplicate `ExecutionReport` entries in the QFJ `FileStore` delivered to clients via `ResendRequest` |
| Crash mid-IOC/FOK sweep (events appended but watermark not yet advanced) | On restart: append `RECOVERY_FENCE` to event log (Rule P-19); replay the command fully; `AuditEventConsumer` skips entries in the orphan range `[eventLogSafePosition, RECOVERY_FENCE_index)` | Without the `RECOVERY_FENCE`, the orphan partial entries and the recovery-complete entries for the same command both exist in the event log; the audit consumer would process the same fills twice, producing duplicate trade records |
| BookChanged log append failure | Log WARN, drop event, increment counter, continue | Derived data; market data consumer re-derives on restart |
| Corrupt snapshot file | Skip; attempt next-oldest; if none valid, replay from start of command log | CRC32 verification ensures only valid snapshots are loaded |
| Snapshot Phase 2 write failure (disk full, I/O error) | Log WARN with snapshot path and error; release `snapshotReady` buffer back to the pool; do not notify the log-trimmer (no `live → rename` rename occurred, so the log-trimming job's criteria are unchanged); retry at next scheduled snapshot interval. If consecutive failures exceed `market.persistence.snapshot-max-consecutive-skips`, emit a second WARN summarising the consecutive failure count. | Snapshot failures are non-fatal: the command log remains the authoritative recovery source. Releasing the buffer allows the matching thread to produce new snapshots; not notifying the log-trimmer ensures log segments are not trimmed against a snapshot that was never successfully written. |
| Disk full | Treated as append failure per use case (FATAL for durable logs, WARN for BookChanged) | Consistent with failure-mode policy |

## Monitoring Counters (Snapshot)

| Counter | Type | Description |
|---------|------|-------------|
| `matching.snapshot.serialize.ns` | timing | Wall time (ns) for Phase 1 serialization on the matching thread |
| `matching.snapshot.io.ns` | timing | Wall time (ns) for Phase 2 file I/O on `SnapshotIoThread` |
| `matching.snapshot.skips.total` | counter | Number of snapshot triggers skipped because I/O thread was still busy |

## Open Questions

None
