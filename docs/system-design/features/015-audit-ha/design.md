# Feature 015 — Audit Layer High Availability: Design

## Summary

The audit layer is the simplest HA component: it requires no lease, no warm standby, and no quiescence gating. Its HA design is entirely based on watermark-driven catch-up from the matching layer's durable event log. The audit process can be stopped, updated, and restarted at any time without coordinating with any other layer. The only operational risk is that the watermark position falls before the earliest retained log segment, which is mitigated by event log retention configuration and monitoring.

## Scope

**In scope:**
- Watermark file format, durability, and update protocol
- Chronicle Queue tailer configuration and catch-up protocol
- Rolling update procedure
- Corrupted event log entry handling
- Multi-shard tailer management
- Topology A in-memory queue variant

**Out of scope:**
- Trade record store schema and write path — see tech-design modules
- Event log format and ownership — see [Feature 009](../009-persistence/requirements.md)
- Audit event types (what constitutes an auditable event) — see domain model

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| Watermark storage location | Same database as trade records (`audit_watermarks` table, managed by Flyway) | Consolidates durable state into one store; watermark and trade record writes can be made transactional (same `Connection`), eliminating the risk of writing a record without advancing the watermark |
| Watermark update timing | In the same transaction as the trade record insert (`INSERT + UPDATE` in one commit) | Prevents the gap where a record is written but the watermark is not advanced; on restart, replay begins from the last committed watermark and re-processes any in-flight entries; duplicates are handled by idempotent upsert |
| Idempotency on re-processing | Trade record inserts use `INSERT ... ON CONFLICT (shard_id, seq_no) DO NOTHING` *(T-0524, [ADR 063](../../system/decisions/063-consumers-read-the-output.md): the key is `(shard_id, log_incarnation, seq_no, record_n)`, checked before the insert, and a matching cluster's shard keeps its place in `audit_output_places`)* | Chronicle Queue replay may re-deliver entries when the watermark commit is lost; the uniqueness constraint prevents duplicate trade records |
| Corrupted entry handling | Log WARN + skip + increment counter; terminate after N consecutive corrupt entries | Individual entry corruption (e.g. truncated write at crash time) is a known Chronicle Queue edge case at log boundaries; skipping one entry is safe because the audit trail is advisory, not transactional; consecutive corruption indicates a systemic problem that warrants process exit |
| Consecutive corruption threshold | `market.audit.ha.max-consecutive-corrupt-entries` (default 3) | One corrupt entry at the tail of a crashed log segment is expected; more than two or three consecutive corrupt entries suggests data corruption beyond a clean tail truncation |
| Rolling update coordination | None required | The event log is Chronicle Queue, which persists indefinitely (within retention); the new binary reads the watermark and catches up; no handshake with the matching layer is needed |
| Topology A | In-memory `SpscArrayQueue` draining; no watermark; no catch-up | Single-process topology has no persistence requirement; the audit consumer runs on the same thread as the matching off-path queue; a crash loses the in-memory state, which is acceptable in Topology A |
| Multi-shard | One `ChronicleQueueTailer` and one `audit_watermarks` row per shard | Each shard has its own independent event log; shards are processed concurrently on the same `AuditEventConsumer` thread using a round-robin draining loop |

## Implementation Approach

### Watermark Table

Flyway migration creates the following table alongside the existing `market_trade_records` table:

```sql
CREATE TABLE audit_watermarks (
    shard_id   INTEGER     NOT NULL PRIMARY KEY,
    position   BIGINT      NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

On `AuditEventConsumer` startup, one row per shard is read to determine the resume position. If no row exists for a shard, catch-up begins from the earliest available log segment (position 0).

### Transactional Watermark Update

For each event entry successfully processed and written to `market_trade_records`:

```sql
BEGIN;
INSERT INTO market_trade_records (...) ON CONFLICT (shard_id, seq_no) DO NOTHING;
UPDATE audit_watermarks SET position = ?, updated_at = now() WHERE shard_id = ?;
COMMIT;
```

If the `COMMIT` fails (JDBC exception, connection lost), the watermark is not advanced. On restart, the entry is re-delivered by the tailer and the `INSERT ... DO NOTHING` handles the duplicate. Correctness is maintained: every fill is recorded exactly once in `market_trade_records`.

The Chronicle Queue tailer position is reset to the watermark value on startup; no in-memory tailer state is persisted separately.

### Catch-Up Protocol

On startup (Topology B/C):

1. Read `audit_watermarks` for all shards. For each shard, compute `resumePosition = watermark.position + 1`.
2. Open one `ChronicleQueueTailer` per shard at `resumePosition` using `tailer.moveToIndex(resumePosition)`.
3. Drain each tailer in a round-robin loop until all tailers are at the live tail.
4. Emit `audit.catchup.events.processed` counter on completion.
5. Enter live-tail mode: continue draining each tailer as new events arrive.

### Corrupted Entry Handling

`AuditEventConsumer` wraps the tailer read in a try-catch:

```
for each tailer in round-robin:
    try:
        entry = tailer.readEntry()
        if entry == null: continue (no new data)
        validate entry: check header magic bytes, length field, payload checksum
        if valid: process entry, write trade record, update watermark
        consecutiveCorrupt[shard] = 0
    catch CorruptEntryException:
        log WARN (shard, tailer.index(), exception message)
        increment audit.corrupt.entries.total
        consecutiveCorrupt[shard]++
        if consecutiveCorrupt[shard] > market.audit.ha.max-consecutive-corrupt-entries:
            log FATAL (shard, consecutive count)
            System.exit(1)
        tailer.moveToIndex(tailer.index() + 1)  // skip corrupt entry
        continue
```

**Single corrupt entry at log tail:** common after a crash that truncated the last append. Handled by WARN + skip. The matching layer does not re-write events; this entry is simply absent from the audit trail. Regulatory note: a WARN counter increment provides an auditable signal for compliance review.

**Multiple consecutive corrupt entries:** indicates a systemic issue (disk corruption, hardware fault, or Chronicle Queue bug). Process exits; operator must repair or replace the disk and restore from backup.

### Multi-Shard Round-Robin Draining

`AuditEventConsumer` maintains a list of (shard_id, tailer, consecutiveCorrupt) tuples. On each iteration of the main loop, it polls each tailer once in order. A shard with no available data is skipped without blocking. This is a cooperative, single-threaded model — no executor or lock is required.

If one shard's tailer falls significantly behind (e.g. due to processing errors on that shard), the other shards continue draining normally. Shard lag is monitored via `audit.shard.{N}.lag.events`.

### Rolling Update Procedure

1. **Stop** the audit process (`SIGTERM`; Spring `ApplicationContext.close()`).
2. **Wait** for the current transaction to commit (graceful shutdown hooks in `AuditEventConsumer.close()` drain the in-flight batch and commit).
3. **Deploy** updated binary.
4. **Restart** the process. On startup:
   - Read watermarks from DB.
   - Open tailers at resume positions.
   - Catch up from watermark to current log tail.
   - Enter live-tail mode.
5. **No coordination** with matching, session, or market data layers is required at any step.

**Maximum catch-up window** = `downtime × fill-rate`. At 10 000 fills/s and 30 s planned downtime, this is 300 000 entries — typically < 10 s of replay.

### Retention Gap Handling

If `resumePosition` for a shard falls before the earliest retained Chronicle Queue segment (i.e. the segment containing `resumePosition` has been deleted by the log-trimming job):

1. Log ERROR: `shard={N}, expected-position={P}, earliest-available={E}, gap={E-P} events`
2. Increment `audit.watermark.gap.total`.
3. Resume from position `E` (earliest available).
4. All fill events between P and E are permanently absent from the `market_trade_records` table. This is a compliance-relevant gap; the operator must be notified and the gap investigated.

## Data Flow

```mermaid
sequenceDiagram
    participant ML as Matching Layer Event Log
    participant AEC as AuditEventConsumer
    participant DB as Trade Record Store (DB)
    participant WM as audit_watermarks (DB)

    Note over AEC: [startup] read watermarks from DB
    AEC->>ML: open tailer at watermark position per shard
    loop Catch-up
        ML->>AEC: deliver events from watermark to tail
        AEC->>DB: INSERT trade record (ON CONFLICT DO NOTHING)
        AEC->>WM: UPDATE watermark (same transaction)
    end
    Note over AEC: watermark = current log tail; enter live-tail mode
    loop Live tail
        ML->>AEC: new event
        AEC->>DB: INSERT trade record
        AEC->>WM: UPDATE watermark
    end
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| JDBC connection lost during commit | Transaction rolls back; watermark not advanced; entry re-processed on reconnect | Idempotent `INSERT ... DO NOTHING` handles duplicate; watermark update and record insert are in same transaction |
| Single corrupt Chronicle Queue entry | Log WARN; increment counter; skip entry; continue | Tail truncation after crash is a known Chronicle Queue edge case; one skip is safe |
| Consecutive corrupt entries > threshold | Log FATAL; process exits | Systemic corruption; operator must intervene |
| Watermark position before earliest log segment | Log ERROR with gap range; resume from earliest; increment gap counter | Operator must audit for regulatory gap; process continues to serve from available data |
| Audit process killed mid-transaction | Transaction rolls back on restart; entry re-delivered and re-processed | Standard JDBC transactional semantics; idempotency ensures correctness |
| Shard added to config without existing watermark row | Treat as new shard; start from position 0 (earliest available segment) | New shard is a fresh audit trail; no historical events to catch up unless segment 0 is retained |

## Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.persistence.audit-log-retention-days` | integer | required | Governs event log retention; directly bounds the maximum restorable catch-up window; absent = logs retained indefinitely |
| `market.audit.ha.max-consecutive-corrupt-entries` | integer | 3 | Number of consecutive corrupt Chronicle Queue entries before FATAL + process exit |

## Edge Cases

| Scenario | Handling |
|----------|---------|
| Audit process restarts multiple times in rapid succession | Each restart reads the committed watermark; no double-counting or skipped entries |
| Trade record store unavailable at startup | `AuditEventConsumer` retries DB connection with exponential backoff; Chronicle Queue tailers wait; `RecoveryHealthIndicator` stays PENDING |
| Event log segment deleted between watermark read and tailer open | Resume from earliest available segment; log gap per Retention Gap Handling above |
| Shard is removed from config | Its tailer is not opened; its watermark row remains in the DB (benign); no action required |
| Very large catch-up (extended audit process outage, e.g. 24 h) | Catch-up may take minutes; audit process reports progress via `audit.catchup.events.processed` counter; all other layers continue unaffected |

## Open Questions

None
