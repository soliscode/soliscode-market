# Design Review: Persistence and Recovery — 2026-05-04

> Reviewer: .ai/agents/system-review/persistence-recovery-validator.md
> Scope: Feature 035 persistence and recovery paths

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Missing] AuctionPendingQueue snapshot interaction unspecified.** F-009 design.md snapshot format documents `OrderBook + StopList` only. ADR-018 and tech-design note the queue is "in-memory only; reconstructed by command-log replay," but the snapshot spec does not explicitly state this. Recommended fix: add a sentence to F-009 snapshot design and ADR-018 "Consequences" stating: "Because the `AuctionPendingQueue` is reconstructed by command-log replay from `snapshotSeqNo`, the snapshot boundary is the correct and complete reconstruction baseline — every `NEW_ORDER` command that populated the queue since the snapshot is present in the command log segment starting at `snapshotSeqNo` and will be routed to the queue on replay by the same `route()` switch that operated in live execution."

2. **[Missing / TD-17] Cross-session GTC ownership — conditional code path never verifies the negative case.** The design says `SessionRegistry` "reuses the integer sessionId on subsequent logons within the JVM lifetime" — only within a single JVM. A process restart produces a new JVM. AC-044/AC-045 (cross-session, day-later logon) are system tests assigned to `GtcPersistenceSystemTest` in Topology A (no persistence). The interaction between session-id regeneration across JVM restarts and GTC ownership is tested only in Topology A. Recommended fix: add a Topology B/C port of `GtcPersistenceSystemTest` that performs a full process restart (not just a disconnect) and verifies AC-044/AC-045 against the post-restart state. Mark TD-17 as a required implementation step (not conditional) for the cross-restart scenario, and specify when `reassociateBySenderCompID` must be called relative to the session-layer recovery sequence (before or after `EventLogCatchUpReader.catchUp()`).

3. **[Missing] EOD CANCEL_ALL_DAY interaction with pending MOC/LOC — ordering invariant not specified in F-009 recovery sequence.** If a crash occurs between the `→CLOSED` state-transition command being written and the `AuctionPendingQueue.drain(expireStagedOrder)` executing, recovery replays the `CLOSED` transition, which re-drains and re-expires the queue. The session layer's `EventLogCatchUpReader` may have already written the orphan-range expiry event before the crash. The F-009 P-19c note states "the audit consumer must perform an idempotent write" but the session-layer analogue is not stated. Recommended fix: add a rule that `ExecutionReportBuilder`'s catch-up write to the QFJ store is idempotent on `(clOrdID, execType, execID)` for `ExecType=Expired` events emitted by auction-order residual expiry.

4. **[Missing] AuctionPendingQueue drain ordering is not fully deterministic across replay when skip-subset logic is involved.** Two code paths are mentioned without specifying which is canonical. Replay determinism requires the order in which non-matching entries are re-added is identical to the original. `Long2ObjectHashMap` iterates in hash-order (not insertion order). Rule QUE-2 requires FIFO arrival order. Recommended fix: specify that `AuctionPendingQueue` maintains insertion-order for each partition, either by separate data structures for opening and closing partitions (two `Long2ObjectHashMap` instances + parallel `LongArrayList` for insertion-order tracking) or by maintaining explicit ordering.

5. **[Condition] ExecType=Expired at uncross — event-log persistence path inferred, not stated.** `ExecType=Expired` events flow through `EventLogWriter` per the standard matching event path (P-04), but the design does not explicitly state this. Recommended fix: add to F-035 tech design Recovery Notes: "Residual-expiry events (`ExecType=Expired`) emitted by `expireResidualAuctionOrders` are appended to the matching event log via the standard `EventLogWriter` path (Rule P-04), ensuring they are recoverable via `EventLogCatchUpReader.catchUp()` by the session layer on restart."

---

## Well-Specified Areas

**GTC persistence story.** The "GTC rides on existing rails" claim is well-founded. Rule P-02 idempotent replay, Rule P-06 snapshot-plus-replay recovery, and `MatchingRecoveryCoordinator` collectively guarantee a resting GTC order's `OrderState` is fully reconstructed without a dedicated GTC store. EOD preservation chain (GTC-3) is consistent with F-029. Session-side recovery via `EventLogCatchUpReader.catchUp()` correctly replays the `OrderContext` log. No new persistence structure required and none introduced.

**AuctionPendingQueue in-memory reconstruction rationale.** ADR-018 explicitly addresses why a separate durable queue is not needed and why this is not a violation of the sequencer-sole-writer rule (ADR-010). Sound argument: every `NEW_ORDER` command is durably sequenced before reaching `InstrumentProcessor`.

**State transition replay triggering drain.** Correctly specified that `handleStateTransition` runs the drain unconditionally at `CLOSED→PRE_OPEN` and `CONTINUOUS→PRE_CLOSE`. State-transition commands are themselves sequenced; replay triggers the drain in exactly the same position relative to surrounding `NEW_ORDER` commands. Deterministic and correct provided drain is total-order with respect to commands processed before and after — guaranteed by single-threaded per-instrument model.

**IOC/FOK handling across recovery.** IOC and FOK orders are transient by construction; correctly handled by existing P-19e: full re-execution from scratch on replay.

**Snapshot mechanism.** Two-phase snapshot (serialise on matching thread into pre-allocated buffer, flush on background I/O thread) well-specified for `OrderBook + StopList`. `AuctionPendingQueue` correctly excluded from snapshot payload.

**EOD CANCEL_ALL_DAY live-path ordering.** Correctly specified: drain and expire `AuctionPendingQueue` (via `expireStagedOrder`) before `CANCEL_ALL_DAY` runs. Staged MOC/LOC orders receive `ExecType=Expired` rather than `ExecType=Canceled`. No overnight survival possible.

**Freeze gate correctness.** `isNewOrderFrozen()` and `isCancelFrozen()` evaluated on the matching thread against existing `auctionUncrossDeadlineNanos`. No new timer threads, no cross-thread shared state, no allocation. Gate fires before STAGED routing decision (per AC-037).

**OrdRejReason consistency.** Note: requirements vs. tech-design discrepancy is a documentation gap, not a correctness gap. Should be harmonised before implementation.

**SBE schema extension is additive.** TD-14 specifies new enum values are additive (no `blockLength` bump, no schema version bump, existing decoders forward-compatible).

---

## Gaps Found

### Gap 1 — Snapshot does not capture AuctionPendingQueue; spec does not confirm replay coverage
Recommended fix: see Condition 1.

### Gap 2 — Cross-session GTC session-id stability not verified for cross-restart scenario
Data loss/correctness risk: None for matching layer (order is still in book). Session-layer risk: participant cannot cancel via `OrderCancelRequest` (gets "not found"), leading to phantom resting order. Market-integrity risk if order matches against counterparty but owning participant cannot receive `ExecutionReport`.
Recommended fix: see Condition 2.

### Gap 3 — FIFO ordering of AuctionPendingQueue drain not guaranteed by underlying data structure
On replay, hash-table state is rebuilt from scratch. Hash-collision resolution depends on insertion order and load factor at each insertion. If `orderId` values collide differently on replay (due to different load-factor progression), hash-order iteration may differ, producing a different drain order than the live run. Replay non-determinism bug.
Recommended fix: see Condition 4.

### Gap 4 — ExecType=Expired for staged-order expiry at EOD crash-mid-drain: session-layer idempotency not specified
Recommended fix: see Condition 3.

---

## Cross-Feature Inconsistencies

**OrdRejReason=8 vs. =11 for coherence violations.** Documented elsewhere; not a correctness issue here.

**STAGED routing during PRE_CLOSE: design says BOOK, state-transition description says drain-first.** The tech design says route directly to BOOK during PRE_CLOSE. POL-2 says acceptance into AuctionPendingQueue. The distinction does not affect correctness (order ends up in book either way), but creates ambiguity about queue contents at any given time, and affects cancel routing (TD-9: queue-first lookup). Recommended fix: update POL-2 to state explicitly that "when the instrument is already in the eligible pre-phase or COLLECTING sub-phase at submission time, the order routes directly to the OrderBook rather than through the queue."

**Snapshot spec and AuctionPendingQueue.** F-009 snapshot design states snapshot captures "OrderBook and StopList state." ADR-018 states queue is "reconstructed from command-log replay." Consistent only by implication. Add explicit cross-reference.

---

## Configuration Gaps

No new configuration keys are missing. The three new keys are fully specified with type, default, allowed values, and validation. The `@ConstructorBinding` and `@Value`-fallback pattern is correctly applied.

The snapshot-related configuration is unaffected by F-035. The only missing specification is the explicit statement that queue reconstruction from command-log replay is sufficient (Condition 1).
