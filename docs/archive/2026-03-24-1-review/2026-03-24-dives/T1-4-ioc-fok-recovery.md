# Dive: T1-4 — IOC/FOK Mid-Sweep Crash Recovery Semantics Unspecified

> Review date: 2026-03-24
> Issue: T1-4 from `docs/reviews/2026-03-24-synthesis.md`

---

## The Issue

The synthesis identified that the persistence recovery rules (P-19a through P-19d) document the `RECOVERY_FENCE` mechanism for bounding orphan events in the event log, but never specify the **replay contract** for the specific case of a crash that occurs mid-IOC or mid-FOK sweep. A separate acceptance criterion (AC-P-19e) already names the expected outcome but there is no matching Rule P-19e text. Without a rule, an implementor has no specification to follow and could make incorrect decisions about whether to re-execute, resume, or abort recovery.

---

## Detailed Explanation

### Why IOC/FOK Is a Special Case

An IOC or FOK order is a **single `MatchingCommand`** from the sequencer's perspective — one sequence number, one log entry. However, its execution within `InstrumentProcessor` produces a **variable number of matching events** in sequence:

- One `ExecType=New` event
- Zero or more `ExecType=PartialFill` / `ExecType=Fill` events (one per consumed resting order)
- One final `ExecType=Cancelled` (for IOC residual) or `ExecType=Filled` (for a complete fill)

For FOK specifically, the dry-run check precedes the live sweep; then the live sweep itself produces fills + final status.

All of these events for a single IOC/FOK command are produced within one `processCommand()` call. The watermark (`lastAppliedCommandSeqNo`) is advanced **only after the entire `processCommand()` call completes** — after all fill events and the final cancel/fill have been appended to the event log.

### The Crash Window

The crash window is any moment AFTER the first fill event is appended to the event log but BEFORE the final cancel/fill event is appended (and before the watermark is advanced to seqNo N). In this window:

```
Event log at crash time:
  [complete events for commands 1..N-1]
  [ExecType=New for command N]
  [ExecType=PartialFill #1 for command N]
  [ExecType=PartialFill #2 for command N]
  ← CRASH HERE (fill #3 and Cancelled not yet written)
```

Watermark at crash: `lastAppliedCommandSeqNo = N-1`, `eventLogSafePosition = position just after last event for command N-1`.

The event log tail is **beyond** `eventLogSafePosition`. The orphan detection condition in P-19b fires: a `RECOVERY_FENCE` is emitted at startup.

### What the Idempotency Guard Guarantees (and What It Doesn't)

Rule P-02 says: the matching layer skips any command whose seqNo <= `lastAppliedSeqNo`. Since `lastApplied = N-1` at crash time, command N (`seqNo = N`) is **not skipped** — it is replayed. The idempotency guard correctly ensures the partially-executed command N is re-executed.

However, P-02 does **not say** anything about:
- What book state command N is replayed against
- Whether the IOC/FOK sweep starts from scratch or is resumed
- What happens to the FOK dry-run on replay

P-19a–d document the `RECOVERY_FENCE` for the **audit consumer** — but say nothing about the **matching engine's book state** during the replay of command N.

### Book State Guarantee at Replay

The key correctness property is that when command N is replayed during recovery, the **order book is in exactly the state it was in just before command N was originally submitted**. This property holds because:

1. **Snapshot semantics**: the snapshot records the book state at some log position P <= N-1. After loading the snapshot, the recovery replayer re-applies commands P+1 through N-1 to bring the book to the clean N-1 state.

2. **In-memory mutations are lost**: the partial fills from the original IOC/FOK sweep mutated the in-memory order book (consuming resting orders). These mutations are **never persisted to the snapshot** (the snapshot predates the crash). On restart, the entire in-memory state is discarded and rebuilt from scratch. The partial mutations simply cease to exist.

3. **Watermark as completion gate**: because `lastAppliedCommandSeqNo` tracks **complete** command processing, it reads N-1. The recovery replayer sees command N as unprocessed and executes it from scratch against the clean N-1 book state.

### The Absent Rule P-19e

AC-P-19e already states the expected outcome:

> "After a crash mid-IOC/FOK sweep and restart, the trade record store contains exactly the fills produced by the complete recovery-replay execution, with no duplicates from the pre-crash partial execution"

But there is no Rule P-19e specifying **how** this outcome is achieved and **what invariants hold** during recovery. This is the gap T1-4 is closing.

### FOK Dry-Run on Replay

The FOK dry-run adds a subtlety: on replay, the dry-run is re-executed in full. Because:
- Matching is single-threaded per instrument
- The book state at replay of command N is deterministically identical to the book state before the original submission of command N
- The same `MatchingCommand` bytes are replayed from the durable command log

The dry-run result is guaranteed to match the original result. No special handling is needed for FOK — the determinism guarantee covers it. This should be explicitly stated so implementors don't introduce special "dry-run cache" logic.

### Interaction with the Session Layer (Compound Risk CR-3)

The `RECOVERY_FENCE` bounds the orphan range for the `AuditEventConsumer`. But the session layer's `EventLogCatchUpReader` (Phase C of recovery) also tails the event log from the session's last watermark. If the session's watermark is before the orphan entries, it will encounter them.

P-17 (`DuplicateEventFilter`) uses `eventSeqNo` (Chronicle Queue index) to deduplicate. The recovery-replay fills for command N will have **new, higher** `eventSeqNo` values than the orphan entries (they are appended after the `RECOVERY_FENCE`). The `DuplicateEventFilter` initialized from the session's watermark will accept the new entries.

However, the session layer's `EventLogCatchUpReader` must also skip the orphan range — it must not build `ExecutionReport` messages from orphan partial fills. This is covered by T2-6 (session layer `RECOVERY_FENCE` handling). Rule P-19e should cross-reference T2-6 to make the dependency explicit.

---

## How Similar Systems Handle IOC/FOK Crash Recovery

### LMAX Disruptor-Based Systems (Chronicle Fix Engine, Adaptive Fast Match)

The canonical pattern in these systems is **command-as-atomic-unit**: the command log entry (a single `MatchingCommand`) is the atomic unit of replay. There is no concept of "resuming" a partially-executed command. On recovery, the replay re-executes each command from scratch in sequence. The correctness guarantee is provided by the snapshot + sequential replay restoring the pre-command book state.

Some systems use a "safe watermark" concept (equivalent to `eventLogSafePosition`) to detect partial execution; the response is always to discard in-memory state and re-run, never to resume.

### Chronicle Fix Engine (Real World)

Chronicle Fix Engine (used in FIX trading venues) explicitly documents that:
- Each command in the command journal is atomic for recovery purposes
- On partial execution (crash mid-order-processing), the journal is the source of truth
- Recovery re-applies the command against the recovered book state
- Partial in-memory state is discarded entirely

The engine's equivalent of `RECOVERY_FENCE` is a "recovery marker" appended to the output journal; consumers skip entries before the marker.

### Turquoise / Millennium Exchange (London Stock Exchange Group)

Turquoise's matching engine design (documented in LSE's publicly available technical specifications) treats sweeping orders (IOC/FOK) as atomic operations: the entire sweep either committed or not at the persistence layer. If not committed (crash mid-sweep), the command is re-executed on recovery. The "atomic transaction" is the command log entry, not any individual fill.

### Raft-Based Matching Engines (Jane Street's Async Disco, others)

In systems that use Raft consensus for the matching layer, each log entry (a `MatchingCommand`) is committed atomically. If the state machine crash-recovers and finds the entry is committed but not applied, it applies it from scratch. There is no "partial apply" concept at the state machine level. This maps directly to the design here: the sequencer log (durable, written before matching) is the Raft log; the matching layer is the state machine.

### Key Invariant Across All These Designs

The universal pattern: **the command log is the source of truth; in-memory state is disposable; recovery replays commands to rebuild state**. No system that uses this pattern requires "resumption" logic for partially-executed commands. The correctness guarantee comes from the determinism of the state machine and the completeness of the command log.

---

## Recommendation

### Add Rule P-19e to `docs/system-design/features/009-persistence/requirements.md`

The rule should be placed immediately after P-19d (topology scope) and explicitly state the IOC/FOK replay contract:

---

**Rule P-19e — IOC/FOK Mid-Sweep Replay Contract:**

When the `RECOVERY_FENCE` is emitted (P-19b) and the orphan events in the range `[eventLogSafePosition, RECOVERY_FENCE_index)` correspond to a partially-executed IOC or FOK command (command seqNo N), the following holds on recovery:

1. **Full re-execution from scratch.** The entire IOC/FOK sweep (for command N) is re-executed from the beginning of `processCommand(N, command)`. There is no "resumption" from where the pre-crash execution left off; resumption is incorrect and must not be implemented.

2. **Book state guarantee.** The order book state at the start of replay of command N is the clean state after fully applying commands 1 through N-1. This is guaranteed because:
   - The crash discards all in-memory state (the partial sweep's book mutations were never persisted to a snapshot)
   - Recovery loads the most recent valid snapshot and replays all sequenced commands through N-1 to rebuild the book
   - `lastAppliedCommandSeqNo = N-1` (command N was not fully completed; the watermark was not advanced), which ensures the replayer includes command N in the replay range

3. **FOK dry-run re-executed.** For a FOK command, the dry-run check is re-executed in full as part of the normal `processCommand()` execution. The dry-run result is deterministically identical to the original because: (a) the book state at replay is identical to the book state at original submission, and (b) the same `MatchingCommand` bytes are replayed. No caching or short-circuiting of the dry-run is permitted on recovery.

4. **Orphan events discarded.** The pre-crash orphan fill events (in range `[eventLogSafePosition, RECOVERY_FENCE_index)`) are not used by the recovery replay. The recovery replay produces a fresh, complete set of fill events for command N, appended to the event log at positions after `RECOVERY_FENCE_index`. The audit consumer's handling of the orphan range (P-19c) ensures no duplicate trade records.

5. **Session layer dependency.** The session layer's `EventLogCatchUpReader` must also skip event log entries in the orphan range (see Rule P-19f, Feature 014) to prevent orphan partial-fill `ExecutionReport` messages from being stored in the QFJ message store. See compound risk CR-3.

---

### No Change Required to P-02 or the Recovery Flow

The command-level idempotency guard (P-02) and the recovery flow described in the tech design (`effectiveReplayStart = max(P, W) + 1`, RECOVERY_FENCE emission before replay) are correct as specified. Rule P-19e is purely an **explicit documentation of the implicit invariant** that the recovery mechanism relies on. No algorithmic change is needed.

### Verification

AC-P-19e already exists and correctly describes the outcome. The new rule P-19e provides the specification from which AC-P-19e can be derived. No new acceptance criterion is needed.

---

## Files to Change (per apply)

- `docs/system-design/features/009-persistence/requirements.md` — add Rule P-19e after P-19d
