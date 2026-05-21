# T2-17 Dive: Command Log Retention Has No Standby Watermark Guard

**Review date:** 2026-03-24
**Tag:** T2-17
**Reviewers:** Persistence (condition 7)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

The event log (Feature 009 Rule P-07a) has a two-condition deletion guard: a segment cannot be deleted until both (a) its age exceeds `audit-log-retention-days` AND (b) the audit consumer's watermark has advanced past it. The command log has only a single-condition floor: segments at least `command-log-min-retention-days` (default: 2) old and before the most recent primary snapshot position are eligible for deletion. There is no check that the standby matching process has consumed the segment before it is deleted. If the standby is offline for longer than the retention floor (> 2 days), it may come back to find command log segments it needs for incremental catch-up have already been deleted.

---

## Detailed Explanation

### How the two retention systems work today

**Event log (Rule P-07a):** Two-condition guard. Segment S is deleted only if:
- (a) `age(S) > audit-log-retention-days`, AND
- (b) `auditConsumerWatermark > S.endPosition`

If the audit consumer is offline and (a) is met but (b) is not, the log-trimmer emits WARN and blocks deletion. If the blockage persists beyond `audit-offline-max-hours`, FATAL is emitted and the process exits. The regulatory cost of losing unread audit data justifies the FATAL behavior.

**Command log (Rule P-07):** Single-condition floor. Segment S is eligible for deletion if:
- `age(S) > command-log-min-retention-days` (default 2 days), AND
- `S.endPosition < primarySnapshotPosition`

The two-day floor is documented as a declared safety margin, not a watermark-based guard. No standby position is checked.

### The standby's role and its log dependency

Rule P-11: the standby tails the sequencer command log continuously and processes every command, maintaining a byte-identical replica of the primary's order book state. The standby's `lastAppliedCommandSeqNo` (P-03 watermark) advances in real time during normal operation.

When the standby restarts after an outage, it:
1. Reads its own most recent valid snapshot (snapshot interval default: 300 s)
2. Tails the command log from the snapshot's `lastAppliedSeqNo` position forward
3. Replays commands until caught up to the live log tail

If command log segments covering the range `[snapshot.lastAppliedSeqNo, current]` have been deleted, the standby cannot recover incrementally. It would need either:
- A full state snapshot transfer from the primary (not specified in v1), or
- Manual operator intervention (restore from backup)

### When does the risk materialize?

The two-day floor is safe if the standby is offline for at most 2 days. In practice the standby's own snapshot interval is 300 s — when the standby restarts, it only needs log segments covering the last 300 s of commands, far less than 2 days.

The vulnerable scenario is: **standby offline for > 2 days**. In this case:
1. The standby's own most recent snapshot covers up to some `seqNo N`
2. The primary's trimmer deletes segments before `primarySnapshotPosition > N`
3. On restart the standby tries to replay from `N` but finds the log segments missing
4. Standby cannot catch up; requires manual intervention

The risk is operationally plausible during extended maintenance, infrastructure incidents, or cloud-region failures. It is not guarded against today.

### Why the guard differs between event log and command log

The event log guard (P-07a) exists to protect **regulatory compliance**: deleting event log segments before the audit consumer has processed them would silently erase fill records required for MiFID II / exchange audit obligations. The consequence is irreversible data loss. Hence: FATAL behavior when the guard cannot be satisfied.

The command log guard would protect **standby recovery capability**: deleting a command log segment before the standby has consumed it means the standby must rebuild from scratch rather than incrementally. The consequence is operational (longer failover time, manual intervention) but not a compliance failure — the primary is unaffected. Hence: WARN behavior, not FATAL, is appropriate.

This asymmetry is correct. The question is whether the operational risk is documented and whether a guard is warranted.

### Topology dependency

**Topology B (single machine, multiple processes):** The primary, standby, and log-trimmer all share the same filesystem. The standby's P-03 watermark file is readable by the log-trimmer at a known path (`{standby-watermark-path}`). A standby watermark guard is implementable without any new network protocol.

**Topology C (separate machines):** The standby's watermark file is on a different host. The trimmer (running alongside the primary) cannot read it without a network call. A two-condition guard analogous to P-07a would require a reverse-channel from standby to primary — additional complexity not justified for v1.

---

## How Similar Systems Handle It

### Apache Kafka (ISR-aware log segment deletion)

Kafka's log segment deletion checks the In-Sync Replica (ISR) low watermark before deleting a segment. A segment is only eligible for deletion once all ISRs have consumed past it. If a replica falls out of the ISR set, it no longer blocks deletion — the replica is considered degraded and must resync from a snapshot (replica.fetch.max.bytes / log compaction). The guard is explicit in the Kafka controller protocol; replica positions are tracked centrally.

### Apache BookKeeper (Ledger fragment lifecycle)

BookKeeper tracks per-bookie read positions and delays ledger fragment garbage collection until all registered consumers have advanced past the fragment. The constraint is enforced via the ZooKeeper ledger metadata.

### Chronicle Queue (this project's log library)

Chronicle Queue does not have a built-in multi-consumer retention guard. Roll/delete is purely age-based or size-based. Multi-consumer retention is a design responsibility of the application; Chronicle Queue provides the primitives (tailer position, last index) but not the policy.

### LMAX Disruptor (in-process variant)

The Disruptor's ring buffer cannot overwrite positions until all downstream consumers have advanced past them — this is the "gating sequence" pattern. The ring buffer enforces this invariant at the producer level. Translated to log retention: the Disruptor equivalent would be: don't delete segment S until all registered consumers have advanced past S.endIndex.

### General pattern

Systems with strong HA requirements (Kafka, BookKeeper, Aeron Archive) all implement some form of "minimum consumed position across all consumers" as the deletion floor. The retention floor alone is insufficient when consumers can be offline for longer than the floor.

---

## Recommendation

### Option A: Add P-07b for Topology B; accept risk for Topology C (recommended)

In Topology B, the standby's P-03 watermark file is on the same filesystem. The log-trimmer can read it.

**P-07b — Standby Watermark Guard for Command Log Segment Deletion (Topology B only):**

> No command log segment is deleted before **both** of the following conditions are satisfied:
> (a) The segment's age exceeds `command-log-min-retention-days`, AND
> (b) The standby's `lastAppliedCommandSeqNo` (read from the standby's P-03 watermark file at `market.persistence.standby-watermark-path`) has advanced past the segment's end sequence number.
>
> If condition (a) is met but condition (b) is not (standby is offline or lagging), the log-trimmer emits a `WARN` identifying the segment, the standby's last-known `lastAppliedCommandSeqNo`, and the gap. The segment is retained.
>
> If condition (b) cannot be satisfied for more than `market.persistence.standby-max-lag-days` (default: same as `command-log-min-retention-days`) beyond the age threshold, the log-trimmer emits `WARN` and **proceeds with deletion anyway** — a standby that has been offline for longer than the combined floor is considered degraded; it will require manual snapshot-based resync on restart. This is not a FATAL because the primary's correctness is unaffected; only standby recovery convenience is impacted.
>
> **Topology B only.** In Topology C, the standby's watermark file is on a separate host and is not accessible to the log-trimmer. The two-day floor is the sole guard in Topology C. Operators deploying Topology C should size `command-log-min-retention-days` ≥ their expected maximum planned standby outage duration plus one day of margin.

**Asymmetry with P-07a:** The event log guard uses FATAL when the constraint cannot be satisfied (regulatory obligation). The command log guard uses WARN + proceed because the risk is operational (standby needs manual resync), not a compliance failure. This asymmetry is intentional and correct.

### Option B: Acknowledge as accepted risk (simpler)

If P-07b implementation complexity is not justified for v1, add an explicit accepted-risk note to Rule P-07 and to the Edge Cases section:

> **Accepted risk — standby offline > retention floor:** If the standby matching process is offline for longer than `command-log-min-retention-days`, command log segments consumed by the primary's snapshot but not yet processed by the standby may be deleted. On restart, the standby would be unable to recover incrementally and would require a manual snapshot-based resync from the primary. The two-day floor is the sole guard. Operators requiring stronger standby protection must increase `command-log-min-retention-days` to cover their maximum tolerated standby outage. This is a declared v1 limitation for Topology C; Topology B can implement P-07b (see above) in a future iteration.

### Recommendation

Implement Option A (P-07b for Topology B) for v1 — the Topology B implementation is low-cost (one watermark file read per trimmer cycle) and closes a real operational gap for the most common deployment topology. Accept the risk for Topology C with explicit documentation. Add a configuration validation WARN if `command-log-min-retention-days < 3` in Topology C.

### New acceptance criterion

**AC-P-07d (Topology B):** Command log segment eligible for age-based deletion but standby's `lastAppliedCommandSeqNo` has not advanced past the segment: log-trimmer emits WARN and does not delete the segment.

**AC-P-07e (Topology B):** Command log segment whose standby-lag has exceeded `standby-max-lag-days` beyond the age threshold: log-trimmer emits WARN and deletes the segment; standby is treated as degraded.

---

## Summary of Recommended Changes

| Document | Location | Change |
|----------|----------|--------|
| `requirements.md` (Feature 009) | After Rule P-07a | Add Rule P-07b: standby watermark guard for command log, Topology B only |
| `requirements.md` (Feature 009) | Acceptance Criteria | Add AC-P-07d and AC-P-07e |
| `requirements.md` (Feature 009) | Configuration | Add `market.persistence.standby-watermark-path` and `market.persistence.standby-max-lag-days` |
| `requirements.md` (Feature 009) | Edge Cases | Add explicit accepted-risk note for Topology C standby offline > retention floor |
