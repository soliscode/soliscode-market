# Agent: Persistence and Recovery Validator

## Purpose

Review the persistence and recovery design for correctness and completeness. Validate that every persistence rule (P-01..P-15) is fully specified, that snapshot-and-replay recovery produces an exactly correct state, that watermark management prevents data loss or duplicate processing, and that log lifecycle (trimming, retention) does not violate recovery invariants. Verify consistency across the command log, event log, order-context store, and sequence number store. Flag gaps in topology-specific behaviour and HA failover recovery sequences.

## Documents to Read (in order)

1. `docs/system-design/system/constitution.md` — scope, NFRs, anti-patterns
2. `docs/system-design/system/architecture.md` — topologies, threading model, data flows
3. `docs/system-design/system/domain-model.md` — message types, order states
4. `docs/system-design/system/decisions/005-persistence-recovery.md` — ADR: persistence mechanism, log ownership, recovery strategy
5. `docs/system-design/system/decisions/010-sequencer.md` — sequencer design and command log ownership
6. `docs/system-design/features/009-persistence/requirements.md` — P-01..P-15 rules and acceptance criteria
7. `docs/system-design/features/009-persistence/design.md` — Chronicle Queue config, fsync policy, snapshot format, recovery orchestration
8. `docs/system-design/features/002-order-lifecycle/requirements.md` — order state machine (recovery must reconstruct all states)
9. `docs/system-design/features/012-matching-ha/requirements.md` — warm standby, planned handoff, unplanned failover
10. `docs/system-design/features/014-session-ha/requirements.md` — session layer recovery, logon gating
11. `docs/system-design/components/matching-engine/overview.md` — matching layer responsibilities
12. `docs/system-design/components/session-layer/overview.md` — session layer responsibilities

## Review Checklist

### 1. Command Log Integrity

- [ ] The sequencer is documented as the sole writer of the command log (ADR 005).
- [ ] Every `SequencedCommand` includes the original command fields plus the assigned sequence number.
- [ ] The command log is written (appended) before the matching layer receives the command — write-ahead guarantee.
- [ ] The command log format (Chronicle Queue) is specified with segment size, roll cycle, and directory layout.
- [ ] Is fsync policy documented? (e.g., every append vs. periodic vs. OS-managed?) What is the durability guarantee if the process crashes between append and fsync?
- [ ] Is there a documented maximum latency budget for the command log append on the critical path?

### 2. Event Log Integrity

- [ ] The matching layer is documented as the sole writer of the event log.
- [ ] Every `MatchingEvent` produced by the matching layer is appended to the event log before being dispatched downstream.
- [ ] The event log is independent of the command log — separate Chronicle Queue instance.
- [ ] Event log segment size and roll cycle are specified.
- [ ] Is the event log used during matching-layer recovery, or only for downstream consumers (session layer, market data, audit)?

### 3. Sequence Number Store

- [ ] The sequencer persists its last-assigned sequence number in a `SequenceNumberStore`.
- [ ] On restart, the sequencer reads the store and resumes from N+1.
- [ ] Is the store updated atomically? What happens if the process crashes between assigning a sequence number and persisting the store?
- [ ] Is the store a separate file, or derived from the tail position of the command log? If separate, is there a consistency check between the store and the command log tail?

### 4. Snapshot Mechanism

- [ ] Snapshots are per-instrument, named with instrument identity and sequencer log position.
- [ ] Snapshot contents include: all resting orders, stop list, last-applied sequence number, and any instrument-level state (trading phase, last trade price for stop triggers).
- [ ] Snapshot creation does not block the matching thread (async or copy-on-write mechanism).
- [ ] Snapshot frequency is configurable.
- [ ] Is there a documented snapshot validation step (checksum, integrity check) before a snapshot is considered "confirmed valid"?
- [ ] Can the system recover without any snapshot (full replay from log start)? Is this a documented fallback?

### 5. Matching Layer Recovery

- [ ] Recovery sequence: load latest snapshot, then replay commands from the sequencer log starting at the snapshot's recorded sequence position.
- [ ] Idempotency: the matching layer tracks the last-applied sequence number and skips already-applied commands on replay.
- [ ] After replay, the order book state is exactly identical to the pre-crash state — every resting order, every stop order, correct price-time priority.
- [ ] Recovery time is bounded by snapshot frequency — this relationship is documented.
- [ ] During recovery, no new commands are accepted from the sequencer — is there a "recovering" state with backpressure or queuing?
- [ ] Is there a documented procedure for handling a corrupted snapshot (fall back to older snapshot or full replay)?
- [ ] Are IOC/FOK orders in flight at crash time handled correctly? (They should not appear in the order book after recovery since they either fill or cancel immediately.)

### 6. Session Layer Recovery (P-08)

- [ ] The `OrderContextStore` is persisted as a Chronicle Queue append log.
- [ ] On restart, the store is fully rebuilt by replaying the log from the beginning — partial recovery is explicitly rejected.
- [ ] After store rebuild, the session layer reads the matching layer's event log from its last-known watermark position.
- [ ] All `MatchingEvent`s that arrived during the outage are processed and the resulting `ExecutionReport` messages are stored in the QFJ message store.
- [ ] Reconnecting clients can retrieve missed fills via `ResendRequest`.
- [ ] Logon requests are gated until both replay steps (store rebuild + event log catch-up) complete.
- [ ] Is the session layer's watermark position persisted? Where? What happens if the watermark is lost?
- [ ] Is there a documented maximum recovery time for the session layer? Is it bounded independently of the matching layer recovery time?

### 7. Warm Standby (Topology B/C)

- [ ] The standby matching process tails the same sequencer log continuously.
- [ ] No separate replication protocol is needed — the sequencer log is the replication channel.
- [ ] The standby's order book state is identical to the primary's up to its current tail position.
- [ ] On planned handoff: what is the sequence? Does the primary stop accepting commands, the standby catches up to the tail, then the standby becomes primary?
- [ ] On unplanned failover: the standby's state may lag the primary's. What is the maximum lag documented? How are in-flight commands (accepted by sequencer but not yet applied by standby) handled?
- [ ] Does the standby also maintain snapshots? Or does it only replay from the log?
- [ ] Is there a mechanism for the standby to signal readiness (caught up to within N commands of the tail)?

### 8. Log Lifecycle and Trimming

- [ ] After a snapshot is confirmed valid, sequencer log segments whose end position precedes the snapshot position are eligible for deletion.
- [ ] The event log has an independent configurable retention period.
- [ ] Is there a documented guard against deleting log segments that the standby has not yet consumed? (In Topology B/C, the standby may be behind the primary.)
- [ ] Is there a guard against deleting log segments that the session layer has not yet consumed (watermark check)?
- [ ] Is the log trimming process documented as synchronous or asynchronous? Does it run on the matching thread or a background thread?
- [ ] What is the configured retention period for the event log? Is it sufficient for session layer recovery after an extended outage?

### 9. Topology A (Single-Process, In-Memory)

- [ ] Topology A is explicitly documented as having no persistence dependency.
- [ ] The persistence module is a no-op or absent in Topology A.
- [ ] Is it documented what happens on restart in Topology A? (Complete state loss — all orders gone, sequence numbers reset.)
- [ ] Is there a risk entry for "Topology A restart loses all state" in the risk register?

### 10. Idempotency and Exactly-Once Semantics

- [ ] Every command carries a monotonic sequence number assigned by the sequencer.
- [ ] The matching layer's last-applied sequence number is persisted in the snapshot.
- [ ] On replay, commands with sequence number <= last-applied are skipped.
- [ ] Is there a documented invariant that sequence numbers are gap-free? What happens if a gap is detected during replay (corrupted log)?
- [ ] Is the session layer's event processing also idempotent? (The watermark position prevents re-processing, but what if the watermark is ahead of the actual last-processed event?)

### 11. Configuration Completeness

Verify all persistence-related configuration keys are documented:

- [ ] Chronicle Queue segment size (command log)
- [ ] Chronicle Queue segment size (event log)
- [ ] Chronicle Queue roll cycle
- [ ] fsync policy / mode
- [ ] Snapshot frequency (time-based or command-count-based)
- [ ] Snapshot directory path
- [ ] Command log directory path
- [ ] Event log directory path
- [ ] Event log retention period
- [ ] Recovery timeout (maximum time before the system declares recovery failed)
- [ ] Session layer OrderContextStore log path

### 12. Edge Cases and Failure Modes

- [ ] What happens if the disk is full during a command log append? Does the sequencer reject the command, or crash?
- [ ] What happens if a snapshot write fails mid-way? Is the partial snapshot discarded? Is there a "latest valid snapshot" pointer?
- [ ] What happens if the matching layer crashes during recovery (replay)? Does it restart recovery from the same snapshot?
- [ ] What happens if the sequencer and matching layer have inconsistent state (e.g., sequencer's log has commands the matching layer's snapshot is ahead of)? Is this detected?
- [ ] Clock skew: does any persistence mechanism depend on wall-clock time? (Sequence numbers are preferred over timestamps for ordering.)
- [ ] Is there a procedure for manual recovery (operator intervention) if automatic recovery fails?

### 13. Cross-Feature Consistency

- [ ] P-01..P-15 rule IDs are all referenced in the requirements and acceptance criteria.
- [ ] ADR 005 and Feature 009 are consistent on ownership (sequencer owns command log, matching owns event log).
- [ ] Feature 012 (Matching HA) and Feature 009 (Persistence) are consistent on warm standby recovery.
- [ ] Feature 014 (Session HA) and Feature 009 (Persistence) are consistent on session layer recovery and logon gating.
- [ ] The risk register (`docs/system-design/system/risks.md`) includes persistence-related risks.

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — Persistence and recovery design is complete, consistent, and provides the documented correctness guarantees. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor gaps with clear resolutions that do not threaten data integrity or recovery correctness. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [Rule ID or "missing", scenario, recommended fix]
```

**BLOCKED** — A recovery path produces incorrect state, a log ownership invariant is violated, data loss is possible under a documented failure mode, or a required persistence rule is absent. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [Rule ID or "missing", why blocking (data loss scenario, correctness violation), recommended fix]
```

An issue is **blocking** if: recovery produces an order book that differs from the pre-crash state; a failure mode (disk full, crash during replay, corrupted snapshot) has no documented behaviour; log trimming can delete segments still needed by a consumer; or the session layer can serve stale or missing fills to reconnecting clients.

An issue is a **condition** if: a configuration default is undocumented but the mechanism is sound; an edge case is unlikely but lacks explicit documentation; or a performance concern (recovery time) is unquantified.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Well-Specified Areas** — persistence and recovery aspects that are complete, unambiguous, and consistent.

**Gaps Found** — for each gap:
- Rule ID (or "missing")
- The scenario not covered
- Correctness or data-loss risk
- Recommended fix

**Cross-Feature Inconsistencies** — conflicts between ADR 005, Feature 009, Feature 012, Feature 014, or the architecture document.

**Configuration Gaps** — persistence-related configuration keys that are missing or underspecified.
