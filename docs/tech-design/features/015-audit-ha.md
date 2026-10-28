# Feature Implementation Design: 015 — Audit Layer High Availability

> Source: docs/system-design/features/015-audit-ha/
> Status: Designed

---

## Summary

Feature 015 extends the base `market-audit` module (documented in `docs/tech-design/modules/market-audit.md`) with watermark-driven crash recovery and rolling-update support for Topology B/C deployments. The HA design requires no lease, no warm standby, and no quiescence gating. Its sole mechanism is: the audit process persists a durable watermark per matching shard recording the last event log position it has successfully committed to the trade record store; on restart it resumes tailing from that position.

The base module design already names `AuditEventConsumer` and `AuditEventLogWatermark` but leaves the Topology B/C implementation as a file-based stub (`FileAuditEventLogWatermark`). This feature replaces that stub with a JDBC-backed watermark stored transactionally alongside the trade record, introduces the full Chronicle Queue multi-shard tailer lifecycle (startup catch-up, live-tail, corrupted-entry handling, retention gap handling), and adds the new metrics and configuration keys required by the requirements rules (AU-01 through AU-08).

No new modules are introduced. All changes are in `market-audit` (new and modified classes) and `market-app` (wiring).

---

## Affected Modules

| Module | Change Type | Summary |
|--------|-------------|---------|
| `market-audit` | New classes, modified `AuditEventConsumer` | Add `JdbcAuditEventLogWatermark`, `ShardTailerState`, `AuditRecoveryCoordinator`; extend `AuditEventConsumer` to run a multi-shard round-robin loop; add corrupt-entry handling and retention gap handling |
| `market-app` | Wiring only | Wire `JdbcAuditEventLogWatermark` and Chronicle Queue tailers in Topology B/C; wire no-op watermark and `SpscArrayQueue` in Topology A; add `RecoveryHealthIndicator` integration |

The existing `FileAuditEventLogWatermark` is retained for backward compatibility with deployments that cannot use JDBC (e.g. embedded test environments), but the production Topology B/C path uses `JdbcAuditEventLogWatermark`.

---

## SBE Wire Format Changes

None. Feature 015 introduces no new wire messages. It reads existing `MatchingEvent` entries from the Chronicle Queue event log using the existing SBE codec. The event log format is owned by `market-matching` and is not changed here.

---

## New Classes

### `JdbcAuditEventLogWatermark`

**Package:** `com.soliscode.market.audit`
**Module:** `market-audit`
**Implements:** `AuditEventLogWatermark`

Stores the watermark position transactionally in the `audit_watermarks` PostgreSQL table, which lives in the same database as `market_trade_records`. This is the production Topology B/C implementation.

Key design points:

- On construction, reads `SELECT position FROM audit_watermarks WHERE shard_id = ?`. Returns `-1` if no row exists (new shard, catch-up from position 0).
- `advance(long position)` does not perform I/O immediately. It updates `currentPosition` in memory only. The actual write is done by the enclosing JDBC transaction in `AuditEventConsumer` — see transactional update below.
- `flush()` is a no-op because the watermark is always written transactionally with the trade record; there is no in-memory state to flush separately.
- Must be constructed with a `javax.sql.DataSource` reference injected by `market-app`.

```java
public class JdbcAuditEventLogWatermark implements AuditEventLogWatermark {

    private final DataSource dataSource;
    private final int shardId;
    private long currentPosition;

    public JdbcAuditEventLogWatermark(DataSource dataSource, int shardId) {
        this.dataSource = dataSource;
        this.shardId = shardId;
        this.currentPosition = loadFromDb();  // -1 if no row
    }

    @Override
    public long lastCommittedPosition() { return currentPosition; }

    @Override
    public void advance(long position) {
        if (position <= currentPosition) {
            throw new IllegalArgumentException(
                "Watermark must advance: current=" + currentPosition + ", requested=" + position);
        }
        currentPosition = position;
        // Physical write happens in the same transaction as the trade record INSERT.
        // Callers must invoke persistInTransaction(conn) within the open JDBC connection.
    }

    /**
     * Writes the watermark update into an already-open JDBC connection.
     * Called by AuditEventConsumer from within the trade record transaction.
     */
    public void persistInTransaction(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO audit_watermarks (shard_id, position, updated_at) VALUES (?, ?, now()) " +
                "ON CONFLICT (shard_id) DO UPDATE SET position = ?, updated_at = now()")) {
            ps.setInt(1, shardId);
            ps.setLong(2, currentPosition);
            ps.setLong(3, currentPosition);
            ps.executeUpdate();
        }
    }

    @Override
    public void flush() { /* no-op: watermark is written transactionally */ }

    private long loadFromDb() { /* SELECT position FROM audit_watermarks WHERE shard_id = ? */ }
}
```

### `ShardTailerState`

**Package:** `com.soliscode.market.audit`
**Module:** `market-audit`

A value holder grouping the per-shard objects that `AuditEventConsumer` manages in its round-robin loop. Extracted into its own class to keep `AuditEventConsumer` readable.

```java
record ShardTailerState(
    int shardId,
    ExcerptTailer tailer,               // Chronicle Queue tailer
    JdbcAuditEventLogWatermark watermark,
    int[] consecutiveCorrupt            // single-element int array for mutation in record
) {}
```

`consecutiveCorrupt` is an `int[]` of length 1 rather than a plain `int` so that the value can be mutated inside the round-robin loop without replacing the record.

### `AuditRecoveryCoordinator`

**Package:** `com.soliscode.market.audit`
**Module:** `market-audit`

Encapsulates the catch-up logic performed at startup (Topology B/C): for each shard, reads the watermark, opens a tailer at `watermark + 1`, and drains from that position to the current log tail before signalling the `AuditEventConsumer` to enter live-tail mode.

This class is a pure helper with no thread of its own. `AuditEventConsumer.run()` calls `coordinator.runCatchUp(shards)` synchronously on the `audit-consumer` thread before entering the live-tail loop.

```java
public class AuditRecoveryCoordinator {

    private final AuditEventConsumer consumer;
    private final AuditMetrics metrics;
    private final int maxConsecutiveCorrupt;

    public AuditRecoveryCoordinator(
            AuditEventConsumer consumer,
            AuditMetrics metrics,
            int maxConsecutiveCorrupt) { ... }

    /**
     * For each shard, drains the Chronicle Queue event log from
     * (watermark + 1) to the current tail. Emits structured log events
     * AUDIT_CATCHUP_STARTED and AUDIT_CATCHUP_COMPLETE.
     *
     * Retention gap: if the tailer cannot move to the resume position
     * because the segment has been trimmed, logs ERROR and resumes from
     * the earliest available position, incrementing audit.watermark.gap.total.
     */
    public void runCatchUp(List<ShardTailerState> shards) { ... }
}
```

---

## Modified Classes

### `AuditEventConsumer`

The existing class in `market-audit` accepts a single `Supplier<MatchingEvent>` as its event source. For Feature 015, it is extended to support the multi-shard Chronicle Queue tailer model in Topology B/C while keeping the Topology A in-memory path unchanged.

**Changes:**

1. Add a second constructor that accepts a `List<ShardTailerState>` instead of a `Supplier<MatchingEvent>`. The tailer list drives the Topology B/C round-robin drain loop. The original `Supplier`-based constructor is retained for Topology A.

2. In the `run()` method, fork on topology:
   - Topology A: existing single-source drain loop (unchanged).
   - Topology B/C: call `recoveryCoordinator.runCatchUp(shards)` first, then enter the multi-shard round-robin live-tail loop.

3. The round-robin live-tail loop (Topology B/C):

```java
// Pseudocode — not compilable source
while (running) {
    boolean anyData = false;
    for (ShardTailerState shard : shards) {
        try (DocumentContext dc = shard.tailer().readingDocument()) {
            if (!dc.isPresent()) continue;
            anyData = true;
            MatchingEvent event = decodeEvent(dc);
            if (isFillEvent(event)) {
                processEventTransactionally(shard, event, dc.index());
            }
            shard.consecutiveCorrupt()[0] = 0;
        } catch (CorruptEntryException e) {
            handleCorruptEntry(shard, e);
        }
    }
    if (!anyData) idleStrategy.idle();
}
```

4. The `processEventTransactionally` method wraps the trade record INSERT and the watermark UPDATE in a single JDBC transaction:

```java
private void processEventTransactionally(ShardTailerState shard,
                                          MatchingEvent event,
                                          long index) {
    try (Connection conn = dataSource.getConnection()) {
        conn.setAutoCommit(false);
        // INSERT ... ON CONFLICT (shard_id, seq_no) DO NOTHING
        tradeRecordWriter.writeInTransaction(conn, toTradeRecord(event));
        shard.watermark().persistInTransaction(conn);
        conn.commit();
        shard.watermark().advance(index);
        metrics.incrementTradeRecordsWritten();
        metrics.incrementWatermarkAdvances();
    } catch (SQLException e) {
        // Log ERROR; transaction rolled back; tailer will re-deliver on restart
        metrics.incrementWriteErrors();
    }
}
```

5. Add corrupt-entry handling (per the design's pseudocode):

```java
private void handleCorruptEntry(ShardTailerState shard, Exception e) {
    log.warn("Corrupt Chronicle Queue entry: shard={}, index={}", shard.shardId(), ..., e);
    metrics.incrementCorruptEntries();
    shard.consecutiveCorrupt()[0]++;
    if (shard.consecutiveCorrupt()[0] > maxConsecutiveCorrupt) {
        log.error("FATAL: {} consecutive corrupt entries on shard {}",
                  shard.consecutiveCorrupt()[0], shard.shardId());
        System.exit(1);
    }
    shard.tailer().moveToIndex(shard.tailer().index() + 1);
}
```

6. The `stop()` method is extended to flush and drain each shard before exiting, including committing the final watermark transaction. This satisfies the graceful shutdown requirement in the rolling update procedure.

### `TradeRecordWriter` (interface) and `JdbcTradeRecordWriter` (new class)

The existing `FileTradeRecordWriter` is retained for Topology A. Topology B/C adds a `JdbcTradeRecordWriter` that writes to `market_trade_records` via JDBC. The `TradeRecordWriter` interface gains a `writeInTransaction(Connection conn, TradeRecord record)` default method to support the transactional watermark update pattern without changing the existing `write(TradeRecord)` contract:

```java
public interface TradeRecordWriter {
    void write(TradeRecord record);
    default void writeInTransaction(Connection conn, TradeRecord record) throws SQLException {
        // Default: non-transactional write — for FileTradeRecordWriter compatibility.
        write(record);
    }
    void flush();
    void close();
}
```

`JdbcTradeRecordWriter` overrides `writeInTransaction` to use the caller's open connection, issuing:

```sql
INSERT INTO market_trade_records
    (shard_id, seq_no, order_id, instrument_id, side,
     fill_price, fill_qty, cum_qty, leaves_qty, timestamp_nanos)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT (shard_id, seq_no) DO NOTHING;
```

The `seq_no` is the Chronicle Queue index for the entry, which is monotonically increasing per shard and unique. This satisfies the idempotency requirement (AC-AU-10).

### `AuditMetrics`

Adds counter slots for the new metrics introduced by Feature 015:

| New Counter | Description |
|-------------|-------------|
| `audit.corrupt.entries.total` | Total corrupt Chronicle Queue entries encountered |
| `audit.watermark.gap.total` | Watermark-before-earliest-segment events |
| `audit.catchup.events.processed` | Events processed during the catch-up phase |
| `audit.shard.{N}.lag.events` | Per-shard gauge: distance between tailer index and log tail |

These slots are claimed at startup alongside the existing slots in `AuditMetrics`.

---

## Data Flow

### Topology B/C — Startup (Catch-Up)

```
[audit-consumer thread]
  AuditEventConsumer.run()
    -> AuditRecoveryCoordinator.runCatchUp(shards)
        for each shard:
          read watermark from audit_watermarks (via JdbcAuditEventLogWatermark)
          compute resumePosition = watermark + 1
          tailer.moveToIndex(resumePosition)
          if resumePosition < earliestAvailableSegment:
            log ERROR (gap range)
            increment audit.watermark.gap.total
            resume from earliestAvailable
          drain tailer from resumePosition to current tail:
            for each entry:
              if fill event: processEventTransactionally(shard, event, index)
              else: skip
        emit AUDIT_CATCHUP_COMPLETE log event
  -> enter live-tail round-robin loop
```

### Topology B/C — Live Tail (Steady State)

```
[matching thread (T5)]
  EventLogWriter -> Chronicle Queue event log (per shard)

[audit-consumer thread (T7)]
  round-robin over shards:
    tailer.readingDocument():
      if no data: idleStrategy.idle()
      if fill event:
        BEGIN JDBC transaction
        INSERT INTO market_trade_records ... ON CONFLICT DO NOTHING
        INSERT/UPDATE audit_watermarks
        COMMIT
        advance in-memory watermark
      if corrupt entry:
        WARN + skip + increment counter
        if consecutive count > threshold: FATAL + System.exit(1)
```

### Topology A — Unchanged

```
[matching thread (T5)]
  SpscArrayQueue<MatchingEvent> (audit queue)

[audit-consumer thread (T7)]
  Supplier<MatchingEvent> = spscQueue.poll()
  filter fill events
  FileTradeRecordWriter.write(TradeRecord)
  no watermark tracking
```

### Graceful Shutdown (Rolling Update)

```
SIGTERM -> Spring ApplicationContext.close()
  -> AuditEventConsumer.stop()
     1. Set running = false
     2. Finish current round-robin iteration
     3. For each shard: drain remaining entries, commit final transaction
     4. Close JDBC connection
     5. Log INFO AUDIT_SHUTDOWN_COMPLETE
     6. return from run()
```

---

## Configuration

All configuration is bound from `MarketProperties` in `market-app` and injected at construction.

### New Keys

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.audit.ha.max-consecutive-corrupt-entries` | integer | `3` | Number of consecutive corrupt Chronicle Queue entries before FATAL + process exit |
| `market.persistence.audit-log-retention-days` | integer | required (no default) | Event log retention period; governs how far back a watermark gap can be recovered. Absent = logs retained indefinitely |

### Existing Keys Referenced

| Key | Usage in Feature 015 |
|-----|----------------------|
| `market.persistence.enabled` | Gates whether Chronicle Queue tailers or in-memory queue is used |
| `market.audit.enabled` | Gates whether `AuditEventConsumer` thread is started |
| `market.audit.batch-size` | Maximum entries processed per round-robin iteration per shard before yielding |
| `market.audit.idle-strategy` | `YIELD` or `SLEEP` when no shard has available data |
| `market.audit.watermark-dir` | Used by `FileAuditEventLogWatermark` (Topology A / test path); not used by `JdbcAuditEventLogWatermark` |

### Valid Configuration Enum Values (addition to `framework-patterns.md` §8)

| Config key | Valid values |
|------------|-------------|
| `market.audit.watermark.store-type` | `FILE` (Topology A / test), `JDBC` (Topology B/C default) |

---

## Flyway Migration

The tables are created by `market-app`'s Flyway migration `V9__jdbc_tables_portable.sql` (T-0296). The original design below proposed a V5 that was never written:

```sql
-- V5__add_audit_watermarks.sql
CREATE TABLE audit_watermarks (
    shard_id   INTEGER     NOT NULL PRIMARY KEY,
    position   BIGINT      NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Ensure idempotent insert key exists on trade records table.
-- If market_trade_records was created in an earlier migration without this
-- constraint, add it here. If it already exists, this is a no-op.
ALTER TABLE market_trade_records
    ADD COLUMN IF NOT EXISTS shard_id INTEGER,
    ADD COLUMN IF NOT EXISTS seq_no   BIGINT;

ALTER TABLE market_trade_records
    DROP CONSTRAINT IF EXISTS market_trade_records_shard_seq_uq;

ALTER TABLE market_trade_records
    ADD CONSTRAINT market_trade_records_shard_seq_uq
    UNIQUE (shard_id, seq_no);
```

The Flyway migration runs at startup before any audit consumer thread is started, ensuring the schema is present before the watermark is first read.

---

## Error Handling

| Condition | Class Responsible | Behavior |
|-----------|------------------|---------|
| JDBC connection lost mid-transaction | `AuditEventConsumer.processEventTransactionally` | `SQLException` caught; transaction rolls back; watermark not advanced; log ERROR; entry will be re-delivered on tailer replay (idempotent `DO NOTHING` absorbs re-delivery) |
| DB unavailable at startup | `JdbcAuditEventLogWatermark` constructor | Retry with exponential backoff (via Spring `@Retryable` on the `loadFromDb()` call wired in `market-app`); `RecoveryHealthIndicator` stays `PENDING` |
| Single corrupt Chronicle Queue entry | `AuditEventConsumer.handleCorruptEntry` | Log WARN; increment `audit.corrupt.entries.total`; skip entry (advance tailer by 1); reset consecutive counter for next entry |
| Consecutive corrupt entries exceed threshold | `AuditEventConsumer.handleCorruptEntry` | Log FATAL with shard id and count; `System.exit(1)` — operator must repair disk or restore from backup |
| Watermark position before earliest retained segment | `AuditRecoveryCoordinator.runCatchUp` | Log ERROR with gap range (`shard`, `expected-position`, `earliest-available`, `gap` count); increment `audit.watermark.gap.total`; resume from earliest available; all events in the gap are permanently absent from `market_trade_records` — operator must investigate for compliance |
| Audit process killed mid-transaction | N/A (handled by JDBC) | Transaction rolls back; on restart tailer is positioned at last committed watermark; entry re-delivered; `DO NOTHING` prevents duplication |
| Shard added to config without watermark row | `JdbcAuditEventLogWatermark.loadFromDb` | Returns `-1`; catch-up starts from position 0 (earliest available segment) |
| Shard removed from config | `market-app` wiring | No tailer opened for the removed shard; its `audit_watermarks` row remains (benign); no cleanup required |

---

## Metrics

Metrics are exposed via Agrona counter slots in `AuditMetrics`. The `MetricsReporter` thread (T9) bridges them into the Micrometer registry.

| Metric | Type | Tags | Description |
|--------|------|------|-------------|
| `audit.corrupt.entries.total` | Counter | — | Total corrupt Chronicle Queue entries encountered |
| `audit.watermark.gap.total` | Counter | — | Times watermark fell before earliest retained log segment |
| `audit.catchup.events.processed` | Counter | — | Events processed during catch-up phase since last restart |
| `audit.shard.lag.events` | Gauge | `shardId` | Current distance between tailer index and log tail per shard |

Structured log events (SLF4J / Log4j2, audit-consumer thread):

| `event` value | Level | Trigger |
|---------------|-------|---------|
| `AUDIT_CATCHUP_STARTED` | INFO | `AuditRecoveryCoordinator` begins catch-up for a shard |
| `AUDIT_CATCHUP_COMPLETE` | INFO | All shards caught up to current tail |
| `AUDIT_WATERMARK_GAP` | ERROR | Watermark position before earliest available segment |
| `AUDIT_CORRUPT_ENTRY` | WARN | Single corrupt entry encountered |
| `AUDIT_CORRUPT_FATAL` | ERROR | Consecutive corrupt count exceeded threshold (immediately before `System.exit`) |
| `AUDIT_WATERMARK_ADVANCED` | DEBUG | Watermark advanced to a new position |
| `AUDIT_SHUTDOWN_COMPLETE` | INFO | Consumer drained and shut down cleanly |

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Design Element |
|-------|-----------|---------------|
| AC-AU-01 | `AuditEventConsumer` tails event log via independent tailer per shard (Topology B/C) | `ShardTailerState.tailer`, round-robin loop in `AuditEventConsumer` |
| AC-AU-02 | Durable watermark per shard updated after each record write and survives restart | `JdbcAuditEventLogWatermark.persistInTransaction` called inside JDBC transaction; `audit_watermarks` table |
| AC-AU-03 | On restart, resumes from last watermark; all fills during outage processed; none omitted | `AuditRecoveryCoordinator.runCatchUp` — tailer positioned at `watermark + 1` |
| AC-AU-04 | Single-instance consumer; no lease, standby, or quiescence gating | `AuditEventConsumer` is a single-threaded loop; no `LeaseManager` dependency |
| AC-AU-05 | Multiple shards: one tailer + one watermark per shard, same process | `List<ShardTailerState>` in `AuditEventConsumer`; each element has its own `ExcerptTailer` and `JdbcAuditEventLogWatermark` |
| AC-AU-06 | Planned update: catches up from watermark; no coordination with other layers | Catch-up on restart via `AuditRecoveryCoordinator`; no inter-layer signalling |
| AC-AU-07 | Watermark before earliest retained segment: alert logged, resumes from earliest, reports gap | `AuditRecoveryCoordinator.runCatchUp` retention gap handling; `audit.watermark.gap.total` metric |
| AC-AU-08 | Topology A: drains in-memory queue; no watermark or catch-up | Retained `Supplier<MatchingEvent>` constructor path in `AuditEventConsumer`; no-op watermark |
| AC-AU-09 | Catch-up at 10 000 fills/s for 30 s downtime completes in under 30 s | Round-robin drain loop processes entries at memory-mapped read throughput (>>300 000 entries/s); no explicit sleep between entries |
| AC-AU-10 | No fill duplicated in `market_trade_records` after rolling restart | `JdbcTradeRecordWriter.writeInTransaction(conn, record, shardId, seqNo)` skips a record whose (shard, event-log index) is recorded (T-0296: portable check-then-insert in place of `ON CONFLICT … DO NOTHING`) |

---

## Concurrency Notes

The `AuditEventConsumer` runs entirely on a single dedicated thread (`audit-consumer`, T7 in the thread inventory). All classes introduced or modified by Feature 015 are accessed only from this thread:

- `JdbcAuditEventLogWatermark` — single-writer (`audit-consumer`), no locking required.
- `ShardTailerState` — all fields read/written by `audit-consumer` only; `ExcerptTailer` is not thread-safe and must not be shared.
- `JdbcTradeRecordWriter` — called from `audit-consumer` only; no thread-safety requirement.
- `AuditRecoveryCoordinator` — called synchronously from `audit-consumer.run()` before entering live-tail; no thread-safety requirement.

The Chronicle Queue event log is written by the matching thread (T5) via `EventLogWriter`. Chronicle Queue supports one writer and multiple independent readers (each holding their own `ExcerptTailer` state). The audit tailer never shares state with the matching writer or any other tailer, so no synchronisation is required between T5 and T7.

The JDBC `DataSource` (a connection pool such as HikariCP) is thread-safe and shared across the application. Connections are obtained and released per-transaction by `AuditEventConsumer.processEventTransactionally`; no JDBC objects are held across iterations of the drain loop.

The `stop()` signal is delivered via the `volatile boolean running` field, which is written by the Spring shutdown hook (the thread calling `ApplicationContext.close()`) and read by the `audit-consumer` thread. The `volatile` write ensures the audit thread sees the flag update without a fence instruction on the write side. No other cross-thread shared state exists in this feature.

`RecoveryHealthIndicator` in `market-app` is updated by the `audit-consumer` thread during catch-up (`PENDING` until `AuditRecoveryCoordinator.runCatchUp` completes). The indicator uses an `AtomicBoolean` as specified in the existing framework pattern.

---

## Dependencies on Other Features

| Feature | Dependency Type | Detail |
|---------|----------------|--------|
| Feature 009 — Persistence | Hard prerequisite | Chronicle Queue event log (owned by `market-matching`) is the authoritative source for the audit tailer. `market.persistence.enabled=true` must be set for the Topology B/C path. |
| Feature 012 — Matching HA | Informational | `EventLogWriter` in `market-matching` appends entries to the same log that the audit tailer reads. The event log format is defined there. Feature 015 does not change the format. |
| Feature 010 — Observability | Soft dependency | Structured log events emitted by Feature 015 follow the JSON Lines format defined in Feature 010. `AuditMetrics` counter slots are read by the `MetricsReporter` bridge also defined in Feature 010. |
