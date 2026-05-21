# Dive: T1-6 — SequenceNumberStore fsync Cost Dominates the 1 ms Latency Budget

> Review date: 2026-03-24
> Issue: T1-6 from `docs/reviews/2026-03-24-synthesis.md`

---

## The Issue

Rule P-12 and AC-P-12a both describe the `SequenceNumberStore` as being written via `FileChannel.force(true)` after **each Chronicle Queue append**. The configuration table for `market.persistence.sequence-number-store-path` reinforces this: "written via `FileChannel.force(true)` after each update." At 50–200 µs per `fsync` syscall on a typical NVMe drive, 10,000 commands/second implies 10,000 fsyncs/second on the sequencer hot path — between 500 ms and 2,000 ms of blocking I/O per second, far exceeding the entire 1 ms N-01 latency budget.

The synthesis also flags that the architecture's §4.2 latency budget table correctly lists Chronicle Queue appends at 1–5 µs but **omits the SequenceNumberStore fsync entirely**, suggesting either the budget is wrong or the rule is wrong.

---

## What the Design Actually Intends

Reading the sequencer tech design (`docs/tech-design/modules/market-sequencer.md`) reveals the resolution:

> **Sequence number persistence:** The current sequence number is written to `SequenceNumberStore` only on shutdown (not per-command). On crash recovery, the sequence number is recovered from the Chronicle Queue log tail position, which is authoritative. The metadata file is an optimization to avoid scanning the entire log.

The implementation confirms this — `sequenceNumberStore.write(nextSequenceNumber - 1)` appears only in the `stop()` method (graceful shutdown), never in `processFrame()` (the per-command hot path). The `SequenceNumberStore` is explicitly labelled in the config table as a "consistency sentinel only — authoritative restart value is the Chronicle Queue log tail."

**The tech design is correct. The requirements (P-12, AC-P-12a, config table description) are wrong.** They describe a per-command fsync that was never implemented and would be catastrophic if it were. The synthesis correctly identified this as a contradiction between the requirements text and the intended behaviour.

---

## Why No Per-Command fsync Is Needed

The `SequenceNumberStore` serves a single purpose: fast sequencer startup. Without it, the sequencer would need to scan the entire Chronicle Queue log from position 0 to determine the last-assigned sequence number. With it, the sequencer skips straight to the stored value (verifying it against the log tail per AC-P-12).

The **authoritative** source of the last-assigned sequence number is always the Chronicle Queue log tail — not the metadata file. This is explicitly documented in P-12 and the edge-case notes: "if SequenceNumberStore > log tail, WARN is logged and log tail is used." The metadata file can lag safely because:

1. **Chronicle Queue durability**: Chronicle Queue is memory-mapped. Appended data is in the OS page cache and visible to other processes immediately. A process crash leaves the page cache intact; the kernel will flush dirty pages. The log tail survives a process crash without any `fsync`.

2. **The metadata file is never ahead of the log**: P-12 mandates "write order: Chronicle Queue append first, then `SequenceNumberStore` update." If the sequencer crashes between the log append and the metadata write, the log tail is at N and the metadata file says N-1 — the sequencer will re-use N-1+1 = N as the next number... but N already exists in the log. Collision detection via idempotency guard handles this. The metadata file lagging is safe; the metadata file leading would be dangerous, which is why the write order exists.

3. **Hardware crash durability**: R-006 explicitly accepts that a hardware crash (power failure, kernel crash) can lose unflushed page cache. The metadata file fsynced per-command gives no advantage here because the Chronicle Queue log itself is page-cache only (no per-append fsync). Both are lost together in a power failure, and both survive a process crash.

There is **no durability benefit** to fsyncing the metadata file per command. The per-command fsync in P-12/AC-P-12a is the worst of both worlds: it adds severe latency cost (50–200 µs per command on the sequencer hot path) while providing no additional crash-recovery safety beyond what Chronicle Queue's page-cache durability already delivers.

---

## Interaction with the Matching-Layer Watermark (P-03/AC-P-19a)

The synthesis also references "AC-P-19a: both values written in a single `FileChannel.force(true)` call after each command completes" for the **matching-layer watermark** (`WatermarkStore`). This is architecturally different from the `SequenceNumberStore`:

- The `WatermarkStore` IS needed for crash recovery — it records `lastAppliedCommandSeqNo` and `eventLogSafePosition`, which determine the replay start point and bound the orphan event range.
- However, the tech design says `WatermarkStore.write()` is called "periodically (every N commands, configurable)" with `market.persistence.watermark-write-interval` defaulting to 100.
- AC-P-19a says "after each command completes" — another contradiction between requirements text and the implemented (configurable batch) approach.

T1-6 is scoped to the **sequencer's** `SequenceNumberStore` (P-12/AC-P-12a). The watermark fsync frequency is a related but separate issue. This dive focuses only on P-12.

---

## Impact on the Latency Budget

The §4.2 latency budget for Topology B/C reads:

> "Chronicle Queue appends (sequencer + matching event log) each add 1–5 µs p99. IPC transport hops add 2–10 µs each. Total Topology B estimated p99 ≈ 30–100 µs"

This is consistent with the tech design's shutdown-only approach: Chronicle Queue memory-mapped appends at ~1–5 µs each, no per-command fsync. If P-12 were implemented as written (per-command fsync, 50–200 µs), a single command through the sequencer in Topology B would add 50–200 µs on the sequencer thread alone, making the budget impossible. The latency budget is silently validated by the tech design's correct approach.

The compound risk CR-2 in the synthesis notes the worst case: a stop-cascade of 400 `submit()` calls combined with per-command fsync overhead would produce backpressure from the sequencer that cascades into the matching thread's latency.

---

## How Similar Systems Handle Sequence Number Persistence

### Apache Kafka

Kafka's partition log maintains a `log.dirs`-level metadata file with the end offset, but this is updated asynchronously — not per-message. The authoritative offset is always the log end offset of the actual segment file. On unclean shutdown, Kafka marks partitions as needing recovery and rebuilds the offset from the log; the metadata file is a startup optimisation only.

### LMAX Disruptor / Agrona Ring Buffer

The Disruptor does not persist sequence numbers at all. If the JVM restarts, the sequences start from 0 against a reconstructed state. For persistent variants (Chronicle Queue-backed), the position is always recovered from the log file itself.

### Chronicle Fix Engine / Chronicle Queue

Chronicle Queue's `ExcerptTailer` maintains an in-memory `index` and does not write metadata per-append. Restart recovery uses `toEnd()` or `toIndex()` on the Queue itself. No separate metadata file is fsynced per-write. This is the exact pattern used by `SequencerLogWriter`.

### Aeron Archive

Aeron Archive maintains a `recording.catalog` file for recording metadata, but this catalog is updated on a background thread and is not fsynced per-encoded frame. The authoritative position for any recording is the file position of the stream data itself.

### The Common Pattern

In every high-performance log-structured system, the pattern is:
1. The **log** is the source of truth for position/offset
2. A **metadata file** is a startup optimisation (avoid scanning the log)
3. The metadata file is updated **asynchronously** or **on graceful shutdown**
4. On unclean shutdown, the authoritative position is recovered from the log tail directly

This is exactly what the `market-sequencer.md` tech design specifies. The requirements text describing per-command fsync is an anomaly that contradicts both the performance requirements and this universal pattern.

---

## Recommendations

There are three locations in the requirements that contain the incorrect per-command fsync description. All three must be updated to match the tech design.

### 1. Update Rule P-12

Current text contains: "written via `FileChannel.force(true)` after each update."

Replace the relevant P-12 sub-rule (from AC-P-12a) to clarify the shutdown-only write strategy and confirm Chronicle Queue log tail as authoritative.

### 2. Update AC-P-12a

Current: `SequenceNumberStore file is a single 8-byte big-endian long; written via FileChannel.force(true) after each Chronicle Queue append`

Replace with: `SequenceNumberStore file is a single 8-byte big-endian long; written on graceful shutdown only (not per-command); on crash, the sequence number is recovered from the Chronicle Queue log tail, which is the authoritative source`

### 3. Update the Configuration Table Description

Current for `market.persistence.sequence-number-store-path`: "single 8-byte big-endian `long`; written via `FileChannel.force(true)` after each update; consistency sentinel only — authoritative restart value is the Chronicle Queue log tail"

Replace: remove "written via `FileChannel.force(true)` after each update"; change to "written on graceful shutdown only".

### 4. Add a Latency Note to P-12

Add an explicit statement that the `SequenceNumberStore` write is **not on the per-command hot path**, confirming the §4.2 latency budget is consistent with this design. This prevents future implementors from re-introducing the per-command fsync based on a literal reading of "consistency sentinel."

---

## Files to Change (per apply)

- `docs/system-design/features/009-persistence/requirements.md`
  - Rule P-12 body: remove per-command fsync language; add shutdown-only write and log-tail-as-authoritative statement
  - AC-P-12a: update to describe shutdown-only write
  - Config table entry for `market.persistence.sequence-number-store-path`: remove "written via `FileChannel.force(true)` after each update"
