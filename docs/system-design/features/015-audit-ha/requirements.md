# Feature 015 — Audit Layer High Availability: Requirements

> See [design.md](design.md) for design decisions and approach.
> The event log is the authoritative audit source per P-04 ([../009-persistence/requirements.md](../009-persistence/requirements.md)).
> See [../../system/architecture.md](../../system/architecture.md) §3.13 for recovery design.
> See [../../system/decisions/005-persistence-recovery.md](../../system/decisions/005-persistence-recovery.md) for event log ownership rationale.

---

## Rules

### Rule 1 — Audit Recovery (Topology B/C)

In Topology B/C, `AuditEventConsumer` tails the matching-layer event log (Chronicle Queue) via an independent tailer per shard. It does not consume from an in-memory queue. This is consistent with P-04, which designates the event log as the authoritative source for the audit module (AU-01).

The audit layer maintains a durable watermark per matching shard recording the event log position of the last fill record successfully committed to the trade record store. The watermark is updated and persisted after each record write (AU-02).

On restart, the audit layer resumes tailing from the last-known watermark position for each shard. All fills that occurred during the outage are processed in sequence order. No fill record is silently omitted (AU-03).

The audit layer requires no lease, no warm standby, and no quiescence gating. The matching-layer event log durably buffers all events during any audit process downtime. The audit process is a single-instance consumer (AU-04).

In Topology B/C with multiple matching shards, `AuditEventConsumer` maintains one independent Chronicle Queue tailer and one watermark per shard. All shards are consumed by the same process instance (AU-05).

### Rule 2 — Rolling Update

For planned updates: stop the audit process; deploy the updated binary; restart. The audit process catches up from the per-shard watermark before entering live-tail mode. No coordination with the matching, session, or market data layers is required (AU-06).

The catch-up window on planned restart is bounded by the event log retention period. If the watermark position falls before the earliest retained log segment, the audit layer logs an alert and resumes from the earliest available position, reporting the gap (AU-07).

### Rule 3 — Topology A

In Topology A, `AuditEventConsumer` drains an in-memory queue. No watermark or catch-up is provided. Fill record durability is not required in the single-process topology (AU-08).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-AU-01 | In Topology B/C, AuditEventConsumer tails the matching-layer event log via independent tailer per shard | Integration |
| AC-AU-02 | Durable watermark per shard is updated after each record write and survives restart | Integration |
| AC-AU-03 | On restart, audit layer resumes from last watermark; all fills during outage are processed in order; none omitted | Integration |
| AC-AU-04 | Audit layer operates as single-instance consumer with no lease, standby, or quiescence gating | Integration |
| AC-AU-05 | Multiple matching shards: one tailer and one watermark per shard, all consumed by same process | Integration |
| AC-AU-06 | Planned update: audit catches up from watermark; no coordination with other layers needed | Integration |
| AC-AU-07 | Watermark before earliest retained log segment: alert logged, resumes from earliest available, reports gap | Integration |
| AC-AU-08 | Topology A: AuditEventConsumer drains in-memory queue; no watermark or catch-up | Unit |
| AC-AU-09 | Catch-up duration after rolling restart is bounded by `downtime × fill-rate`; at 10 000 fills/s and 30 s planned downtime, catch-up completes in under 30 s (300 000 entries at live replay throughput) | Integration |
| AC-AU-10 | On rolling restart, no fill record is duplicated in `market_trade_records`; the idempotent `INSERT ... ON CONFLICT (shard_id, seq_no) DO NOTHING` absorbs re-delivered entries that were committed before the watermark was advanced | Integration |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.persistence.audit-log-retention-days` | integer ≥ 1 | required | Event log retention; directly bounds the maximum restorable catch-up window; absent = logs retained indefinitely |
| `market.audit.ha.max-consecutive-corrupt-entries` | integer ≥ 1 | 3 | Number of consecutive corrupt Chronicle Queue entries before FATAL + process exit |

## Edge Cases

| Scenario | Handling |
|----------|---------|
| Watermark position before earliest retained log segment | Log ERROR with gap range; resume from earliest available; increment `audit.watermark.gap.total`; operator must audit for missed fills |
| Single corrupt entry at log tail (crash-truncated write) | WARN + skip + increment `audit.corrupt.entries.total`; continue; expected at log tail after crash |
| Multiple consecutive corrupt entries | FATAL after `max-consecutive-corrupt-entries` exceeded; indicates systemic corruption beyond a clean tail truncation |
| Trade record store unavailable at startup | Retry DB connection with exponential backoff; Chronicle Queue tailers wait; `RecoveryHealthIndicator` stays PENDING |
| Audit process restarted multiple times in rapid succession | Each restart reads committed watermark; idempotent `INSERT ... DO NOTHING` prevents duplicates |
| Shard removed from config | Orphaned `audit_watermarks` row is benign; no cleanup required |

## Phase 10 Test Coverage Note

Phase 10.5 of [docs/test-coverage-plan.md](../../../test-coverage-plan.md) explicitly says: *"Already largely covered by `AuditRecoveryCoordinator` design and unit tests; add a Topology B end-to-end test only if a regression appears."* No new tests are required for Phase 10.5; the existing `AuditEventConsumer`, `JdbcAuditEventLogWatermark`, and `FileAuditEventLogWatermark` unit tests provide adequate coverage of the audit-side recovery path. The Topology B harness ([`TopologyBSystemTest`](../../../../market-test-support/src/main/java/com/soliscode/market/test/TopologyBSystemTest.java)) is in any case a stub. See the Phase 10 entry in [docs/progress.md](../../../progress.md).

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [009 — Persistence](../009-persistence/requirements.md) | Event log is the authoritative audit source (P-04); event log retention bounds catch-up window |
| [005 — Persistence Recovery ADR](../../system/decisions/005-persistence-recovery.md) | Event log ownership rationale |
