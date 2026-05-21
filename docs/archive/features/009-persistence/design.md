# Feature 009 — Persistence and Crash Recovery: Design

## Summary

Persistence is active only in Topology B (multi-process, single machine) and Topology C (multi-machine). Topology A is fully in-memory; all persistence calls are no-ops. The persistence mechanism is Chronicle Queue (memory-mapped append-only file) for all four durable log use cases, plus per-instrument binary snapshot files for bounded recovery time. Recovery is full-correctness for both the matching layer and the session layer — partial recovery is not acceptable (P-08).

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
- Warm standby (lease acquisition, `TRIGGERED_PENDING` promotion) — see [../012-matching-ha/requirements.md](../012-matching-ha/requirements.md)
- Session layer HA (rolling updates, Logon gating) — see [../014-session-ha/requirements.md](../014-session-ha/requirements.md)
- Audit consumer watermark design — see architecture.md §3.13

---

## Chronicle Queue Configuration

### fsync Policy

All four Chronicle Queue use cases in this system use **OS page-cache backing only — no explicit `fsync` per write**. Chronicle Queue's memory-mapped I/O lets the OS page cache absorb writes and flush asynchronously; this is sufficient because:

1. **Process crashes (the only crash scenario this system handles) do not affect the page cache.** The OS kernel preserves dirty pages across process termination; on restart, all written data is available from the mapped file.
2. **Hardware/power-failure durability is provided by infrastructure** (redundant disks, battery-backed DRAM controllers, RAID), not by application-level fsync.
3. **fsync per write is incompatible with the 1 ms latency NFR.** An NVMe fsync takes 50–200 µs on commodity hardware; applying it on the critical path would consume the entire latency budget.

Per-use-case policy:

| Chronicle Queue use | Who writes | fsync policy | Rationale |
|---------------------|------------|-------------|-----------|
| Sequencer command log | Sequencer thread | None (OS page-cache) | Process-restart durability only; hardware crash handled by infrastructure |
| Matching event log | Matching thread (via `EventLogWriter`) | None (OS page-cache) | Same; audit consumer tails independently with its own watermark |
| Session OrderContext log | Session threads (via `OrderContextStore`) | None (OS page-cache) | Same |
| BookChanged event log (Topology B only) | Matching thread (via `BookChangedLogWriter`) | None (OS page-cache) | Derived data — market data consumer can re-derive from the event log if the BookChanged log is lost |

### Segment Sizing

All Chronicle Queue logs use `RollCycle.DAILY` (one segment file per calendar day, UTC). This gives manageable file sizes and simple filename-based retention management.

| Log | Estimated entry size | Estimated daily volume (10k orders/s) |
|-----|---------------------|--------------------------------------|
| Sequencer command log | 64 bytes (SBE + sequence header) | ~55 GB at max throughput (capped by `max-resting-orders`) |
| Matching event log | 128 bytes (SBE `MatchingEvent`) | ~55 GB at max throughput |
| Session OrderContext log | 256 bytes (variable) | ~1 GB typical |
| BookChanged event log | 512 bytes (variable depth) | ~500 MB typical |

`SingleChronicleQueueBuilder` default block size (64 MB memory-mapped region) is appropriate for all four. No custom `blockSize` override is needed.

### Failure-Mode Policy on Append Failures

A Chronicle Queue append failure (e.g. `IOException`, disk full) must be treated as a fatal event for any log whose loss would violate correctness. The policy by use case:

| Chronicle Queue use | Failure policy | Reason |
|---------------------|----------------|--------|
| Sequencer command log | Log `FATAL`, terminate sequencer process | Cannot guarantee ordering or durability of subsequent commands; continuing silently would corrupt the command log |
| Matching event log | Log `FATAL`, terminate matching process | Event log is the audit record and recovery source; a gap is unacceptable |
| Session OrderContext log | Log `FATAL`, terminate session process | P-08 requires full OrderContextStore reconstruction; a gap makes this impossible |
| BookChanged event log | Log `WARN`, drop the event, increment `bookChangedDropped` counter, continue | Derived data; market data consumer re-derives from the event log on restart; dropping events under disk pressure does not violate correctness |

**Implementation note:** `InstrumentProcessor` wraps the `EventLogWriter.append()` call. If it throws, `InstrumentProcessor` catches, logs at FATAL, and re-throws, causing the matching thread to exit. `SequencerLogTransport.append()` and `OrderContextStore.append()` follow the same pattern in their respective threads.

---

## Latency Budget vs. N-01 NFR

N-01 requires an order-to-execution-report round trip of ≤ 1 ms on loopback under moderate load.

**Topology A:** Chronicle Queue is not used. No persistence latency. N-01 is the target topology.

**Topology B/C:** The critical path in Topology B/C includes two Chronicle Queue appends on the sequencer thread (one for the command log) and one on the matching thread (one for the event log). Expected latency contributions:

| Operation | Expected p99 latency (OS page-cache, NVMe, loopback) |
|-----------|------------------------------------------------------|
| Chronicle Queue append — sequencer command log | 1–5 µs |
| IPC transport (shared-memory, Topology B) | 2–10 µs |
| Matching thread processing + CLOB engine | 10–50 µs |
| Chronicle Queue append — matching event log | 1–5 µs |
| IPC transport (event back to session, Topology B) | 2–10 µs |
| Session thread `ExecutionReport` encoding + FIX send | 5–20 µs |
| **Total estimated p99** | **~20–100 µs** |

The N-01 1 ms target is achievable in Topology B under moderate load. At peak throughput (approaching 10,000 orders/s), the Chronicle Queue appends remain sub-10 µs p99 due to OS page-cache batching; the dominant latency contributors are the matching engine sweep and FIX message encoding. Topology C (multi-machine) adds network round-trip time and is not subject to the same loopback NFR.

---

## Topology A: Persistence No-Op

In Topology A (`market.topology=single-process`):

- `EventLogWriter` is replaced by a `NoOpEventLogWriter` (null object pattern; no Chronicle Queue opened)
- `SequencerLogTransport` is replaced by `InProcessSequencerTransport` (no log file)
- `OrderContextStore` does not open a Chronicle Queue log
- `WatermarkStore` is replaced by an in-memory counter
- `SnapshotWriter` and `SnapshotLoader` are not instantiated

No persistence-related configuration keys are required in Topology A. If any are present they are ignored. The `RecoveryHealthIndicator` reports `UP` immediately in Topology A (no recovery steps to complete).

---

## Command Log and Event Log Lifecycle

**Command log** (owned by sequencer):

- Location: `market.persistence.command-log-dir`
- File naming: `{command-log-dir}/{yyyyMMdd}.cq4` (Chronicle Queue DAILY roll)
- Segment deletion eligibility: a segment whose end sequence number is ≤ the latest confirmed snapshot's recorded sequence position is eligible for deletion; the sequencer calls `StoreFileListener.onReleased()` to delete eligible segments after each new snapshot notification
- Retention floor: at least two days of segments are kept regardless of snapshot age, to allow recovery without the snapshot if the snapshot file is corrupt

**Event log** (owned by matching layer):

- Location: `market.persistence.event-log-dir`
- File naming: `{event-log-dir}/{yyyyMMdd}.cq4`
- Retention: `market.persistence.audit-log-retention-days` (independent of snapshot age; the audit consumer may tail segments long after they are no longer needed for recovery)
- Segment deletion: only segments older than `audit-log-retention-days` are deleted; the audit consumer's watermark must have advanced past a segment before it is eligible

---

## Session Layer OrderContext Log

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

**Replay:** on restart, `OrderContextStore` replays all entries from the beginning of the log. TERMINAL entries mark orders that can be removed from the live map (they are retained in the secondary `clOrdId → orderId` index for D-1 duplicate detection). Replay is single-threaded; Logon requests are gated until replay completes (see `RecoveryHealthIndicator`).

---

## Snapshot Design

**File format:** per-instrument binary snapshot using SBE-encoded `OrderBook` + `StopList` state.

**Naming convention:** `{snapshot-dir}/{instrumentId}_{seqNo}.snap`

- `instrumentId`: the numeric instrument identifier (long, decimal)
- `seqNo`: the sequencer log position at the moment the snapshot was taken (decimal)
- Example: `1001_000000012345678.snap`

**Trigger:** `SnapshotWriter` is triggered by `TradingScheduler` at the configured interval (`market.persistence.snapshot-interval-seconds`, default 300). The trigger is delivered as a control message enqueued on the matching thread's MPSC queue, behind any already-queued commands.

**Consistency mechanism — synchronous serialization on the matching thread:**

All `OrderBook` and `StopList` state is owned exclusively by the matching thread; no other thread reads or writes this state during normal operation (single-threaded per-instrument ownership enforced by `InstrumentProcessor`). Therefore:

- No locks, copy-on-write, or sequence barriers are required to obtain a consistent view.
- When the control message reaches the head of the MPSC queue, the matching thread:
  1. Records the current sequencer log position as `snapshotSeqNo` (the position of the last applied command)
  2. Calls `SnapshotWriter.writeAll()`, which iterates over all `InstrumentProcessor` instances and serializes each instrument's `OrderBook` (SBE-encoded price levels and resting orders) and `StopList` (SBE-encoded stop entries) to `{snapshot-dir}/{instrumentId}_{snapshotSeqNo}.snap`
  3. Appends a CRC32 trailer to each file
  4. Returns to processing the next queued command

`SnapshotWriter` is not a background thread — it runs synchronously on the matching thread during control message handling. Because the matching thread is not processing commands during serialization, the snapshot is guaranteed to reflect a consistent, fully-applied state with no partially-updated books.

**Pause duration and latency impact:** The matching thread is paused for the duration of the file I/O — typically the time to write `N_instruments × ~few KB` to NVMe. At the default 5-minute snapshot interval this pause is entirely off the critical path. Operators with many instruments or slow storage may increase the interval or use a faster storage medium; the snapshot interval is explicitly not subject to the N-01 NFR.

**Validity check:** on load, `SnapshotLoader` verifies a CRC32 trailer. A corrupt snapshot is skipped and the next-oldest is attempted. If no valid snapshot exists, replay begins from the start of the command log.

---

## Recovery Orchestration

Recovery proceeds in the following sequence on matching process startup (Topology B/C):

1. `SnapshotLoader` scans `snapshot-dir`, loads the latest valid snapshot per instrument into `OrderManager` and `ClobMatchingEngine`/`StopList`
2. `SequencerLogReplayer` opens a Chronicle Queue tailer at the snapshot's `seqNo` position and replays commands via `InstrumentProcessor`; each command that has `seqNo ≤ last-applied` (from `WatermarkStore`) is skipped
3. On replay completion, `InstrumentProcessor` sets `RecoveryHealthIndicator` to `RECOVERED`
4. `market-app` (Spring Boot) waits for `RecoveryHealthIndicator.isRecovered()` before opening the matching-layer transport endpoint to session threads

For the session layer, recovery proceeds similarly:
1. `OrderContextStore` replays its Chronicle Queue log from the beginning
2. `ExecutionReportBuilder` tails the matching-layer event log from the stored `SessionEventLogWatermark` position and processes missed fill events into the QFJ message store
3. `RecoveryHealthIndicator` (session-scoped) sets `RECOVERED` when both steps complete
4. The QFJ acceptor is opened for Logon requests only after session recovery is complete

---

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| fsync per write | No — OS page-cache only | Process-restart durability (the primary concern) does not require fsync; hardware crash durability is an infrastructure concern; fsync per write is incompatible with the 1 ms latency NFR |
| Roll cycle | `DAILY` for all logs | Manageable file sizes; simple filename-based retention; aligns with `audit-log-retention-days` granularity |
| Append failure on durable logs | FATAL + process exit | A gap in the command log, event log, or OrderContext log violates full-correctness requirements; silent continuation risks data corruption that is harder to detect than a clean crash |
| Append failure on BookChanged log | WARN + drop + counter | BookChanged is derived; market data consumer re-derives from the event log on restart; dropping events under disk pressure is safe |
| Snapshot trigger | Matching-thread control message | Ensures consistent book state at snapshot time without introducing a separate pause mechanism; adds negligible latency to the triggering message |
| Snapshot consistency mechanism | Synchronous serialization on the matching thread; no locks or copy-on-write needed | Single-threaded ownership means no concurrent readers or writers exist during serialization; a background-thread approach would require either locking (contention risk) or copy-on-write (heap allocation); the synchronous approach is simpler and allocation-free |
| Snapshot naming | `{instrumentId}_{seqNo}.snap` | Enables `SnapshotLoader` to find the latest valid snapshot per instrument by scanning filenames without opening files |
| N-01 applicability to Topology B/C | N-01 is specified for Topology A (loopback, single process) | Topology B/C adds IPC transport hops and Chronicle Queue writes; the expected p99 remains well under 1 ms on loopback for Topology B but is not the target topology for the NFR |
