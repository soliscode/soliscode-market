# Feature 015 — Audit Layer High Availability: Requirements

> The event log is the authoritative audit source per P-04 ([../009-persistence/requirements.md](../009-persistence/requirements.md)).
> See [../../system/architecture.md](../../system/architecture.md) §3.13 for recovery design.
> See [../../system/decisions/005-persistence-recovery.md](../../system/decisions/005-persistence-recovery.md) for event log ownership rationale.

---

## Audit Recovery (Topology B/C)

| ID | Requirement |
|----|-------------|
| AU-01 | In Topology B/C, `AuditEventConsumer` tails the matching-layer event log (Chronicle Queue) via an independent tailer per shard; it does not consume from an in-memory queue; this is consistent with P-04, which designates the event log as the authoritative source for the audit module |
| AU-02 | The audit layer maintains a durable watermark per matching shard recording the event log position of the last fill record successfully committed to the trade record store; the watermark is updated and persisted after each record write |
| AU-03 | On restart, the audit layer resumes tailing from the last-known watermark position for each shard; all fills that occurred during the outage are processed in sequence order; no fill record is silently omitted |
| AU-04 | The audit layer requires no lease, no warm standby, and no quiescence gating; the matching-layer event log durably buffers all events during any audit process downtime; the audit process is a single-instance consumer |
| AU-05 | In Topology B/C with multiple matching shards, `AuditEventConsumer` maintains one independent Chronicle Queue tailer and one watermark per shard; all shards are consumed by the same process instance |

---

## Rolling Update

| ID | Requirement |
|----|-------------|
| AU-06 | For planned updates: stop the audit process; deploy the updated binary; restart; the audit process catches up from the per-shard watermark before entering live-tail mode; no coordination with the matching, session, or market data layers is required |
| AU-07 | The catch-up window on planned restart is bounded by the event log retention period; if the watermark position falls before the earliest retained log segment, the audit layer logs an alert and resumes from the earliest available position, reporting the gap |

---

## Topology A

| ID | Requirement |
|----|-------------|
| AU-08 | In Topology A, `AuditEventConsumer` drains an in-memory queue; no watermark or catch-up is provided; fill record durability is not required in the single-process topology |
