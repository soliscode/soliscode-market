# market-audit Module Design

> Java design for the `market-audit` module -- off-critical-path trade recording and audit log writing. Consumes matching-layer events via an in-memory queue (Topology A) or Chronicle Queue event log (Topology B/C). Never blocks or slows the matching thread. Writes fill records and advances a durable watermark to ensure no trade is lost across restarts.

**Package:** `com.soliscode.market.audit`

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| Annotation-free | No Spring, no QuickFIX/J, no framework annotations. All wiring happens in `market-app`. JDBC access in `JdbcAuditEventLogWatermark` and `JdbcTradeRecordWriter` uses raw `java.sql.Connection` and `PreparedStatement` only — no Spring `JdbcTemplate`. The `DataSource` is injected by `market-app` as a constructor parameter. |
| Depends only on `market-api` at compile time | Layer isolation: audit has no compile-time dependency on transport, codec, matching, or session modules. |
| Off-critical-path only | The audit layer is a consumer of events; it cannot affect the matching hot path. No code in this module is invoked by the matching thread. |
| No event production | Audit reads events; it never writes back to the matching layer, session layer, or any inbound queue. |
| Chronicle Queue is a runtime-only dependency | Present only in Topology B/C; controlled by `market.persistence.enabled` in `market-app`. |

---

## 2. Package Structure

```
com.soliscode.market.audit/
    AuditEventConsumer.java
    AuditEventLogWatermark.java
    FileAuditEventLogWatermark.java
    JdbcAuditEventLogWatermark.java
    AuditRecoveryCoordinator.java
    ShardTailerState.java
    TradeRecordWriter.java
    FileTradeRecordWriter.java
    JdbcTradeRecordWriter.java
    TradeRecord.java
    TradeRecordFormatter.java
    AuditMetrics.java
```

All classes reside in a single flat package. No sub-packages.

---

## 3. Class Inventory

| Class | Type | Responsibility |
|-------|------|---------------|
| `AuditEventConsumer` | Class | Top-level event loop: drains events from the event source (in-memory queue or Chronicle Queue tailer), filters for fill events, writes trade records, advances watermark. Single-threaded. In Topology B/C, runs `AuditRecoveryCoordinator.runCatchUp` synchronously before entering the multi-shard round-robin live-tail loop. |
| `AuditEventLogWatermark` | Interface | Reads/writes a durable watermark per matching shard recording the last event log position successfully committed to the trade record. Used to resume from the correct position on restart. |
| `FileAuditEventLogWatermark` | Class | File-based `AuditEventLogWatermark` implementation. Writes the watermark position atomically to a metadata file (write-to-temp + atomic rename). Used in Topology A and embedded test environments. |
| `JdbcAuditEventLogWatermark` | Class | JDBC-backed `AuditEventLogWatermark` implementation. Persists the watermark to the `audit_watermarks` PostgreSQL table transactionally with the trade record INSERT in a single JDBC transaction. Production Topology B/C path. `advance()` updates in-memory state only; the physical write occurs via `persistInTransaction(conn)` called from within the open JDBC transaction in `AuditEventConsumer`. |
| `AuditRecoveryCoordinator` | Class | Encapsulates startup catch-up logic for Topology B/C. For each shard, reads the watermark, opens the Chronicle Queue tailer at `watermark + 1`, handles retention gaps, and drains from that position to the current log tail before `AuditEventConsumer` enters live-tail mode. Pure helper with no dedicated thread; called synchronously on the `audit-consumer` thread. |
| `ShardTailerState` | Record | Value holder grouping per-shard objects for the round-robin loop: `shardId`, `ExcerptTailer`, `JdbcAuditEventLogWatermark`, and a `consecutiveCorrupt` counter (mutable `int[]` of length 1). Used only by `AuditEventConsumer` in Topology B/C. |
| `TradeRecordWriter` | Interface | Writes fill records (both counterparties) to a durable output. Fully asynchronous -- never called from the matching thread. Includes a default `writeInTransaction(Connection, TradeRecord)` method to support the transactional watermark update pattern. |
| `FileTradeRecordWriter` | Class | `TradeRecordWriter` implementation that appends records to a rolling log file. Used in Topology A. |
| `JdbcTradeRecordWriter` | Class | `TradeRecordWriter` implementation that writes to the `market_trade_records` PostgreSQL table via JDBC. `writeInTransaction(Connection, TradeRecord, shardId, seqNo)` uses the caller's open connection and inserts the record unless its (shard, event-log index) is already recorded, so a replay writes it once; the check and insert run on H2 and PostgreSQL (T-0296). `AuditEventConsumer` passes the shard and the event's index. Used in Topology B/C. |
| `TradeRecord` | Record | Immutable value object representing a single trade side: orderId, instrumentId, side, fillPrice, fillQuantity, cumulativeQuantity, leavesQuantity, timestampNanos. |
| `TradeRecordFormatter` | Class | Formats a `TradeRecord` into the output representation (CSV or JSON Lines). Pre-allocates a `StringBuilder` to avoid per-record allocation. |
| `AuditMetrics` | Class | Holds references to off-heap counter slot IDs for audit-specific metrics. Counter slots are claimed at startup from the shared `CountersManager` and incremented by `AuditEventConsumer`. Includes slots for Feature 015 metrics: `audit.corrupt.entries.total`, `audit.watermark.gap.total`, `audit.catchup.events.processed`, and per-shard lag gauges. |

---

## 4. Interface Contracts

### 4.1 AuditEventLogWatermark

```java
/**
 * Durable watermark tracking the last event log position successfully
 * processed by the audit consumer for a given matching shard.
 *
 * <p>On startup, the audit consumer reads the watermark and resumes
 * tailing the event log from that position. After each batch commit
 * to the trade record, the watermark is advanced.</p>
 *
 * <p>Thread safety: accessed from a single audit consumer thread only.</p>
 */
public interface AuditEventLogWatermark {

    /**
     * Returns the last successfully committed event log position.
     *
     * <p>Returns {@code -1} if no watermark has been persisted (first start).</p>
     *
     * @return the last committed position, or -1
     */
    long lastCommittedPosition();

    /**
     * Advances the watermark to the given position.
     *
     * <p>Called after a batch of trade records has been successfully
     * written to durable storage. The position must be monotonically
     * increasing -- advancing to a position less than or equal to
     * the current watermark is a programming error.</p>
     *
     * @param position the new watermark position
     * @throws IllegalArgumentException if position <= current watermark
     */
    void advance(long position);

    /**
     * Persists the current watermark to durable storage.
     *
     * <p>Called during graceful shutdown to ensure the watermark
     * reflects all processed events. Implementations backed by a JDBC
     * transaction (JdbcAuditEventLogWatermark) may make this a no-op
     * because persistence is handled atomically inside the trade record
     * transaction.</p>
     */
    void flush();
}
```

### 4.2 TradeRecordWriter

```java
/**
 * Writes trade records to durable storage.
 *
 * <p>Each fill produces two trade records -- one per counterparty side.
 * Both records share the same fill price and fill quantity but carry
 * different orderId values (aggressor and resting).</p>
 *
 * <p>Thread safety: accessed from a single audit consumer thread only.
 * Implementations must not assume multi-threaded access.</p>
 */
public interface TradeRecordWriter {

    /**
     * Writes a single trade record.
     *
     * @param record the trade record to write; must not be null
     */
    void write(TradeRecord record);

    /**
     * Writes a trade record within an already-open JDBC connection/transaction.
     *
     * <p>Default implementation delegates to {@link #write(TradeRecord)},
     * ignoring the connection. Implementations that require transactional
     * watermark co-location (e.g. JdbcTradeRecordWriter) override this
     * method to use the caller's connection.</p>
     *
     * @param conn   an open JDBC connection with autoCommit=false
     * @param record the trade record to write; must not be null
     * @throws java.sql.SQLException on JDBC error
     */
    default void writeInTransaction(java.sql.Connection conn, TradeRecord record)
            throws java.sql.SQLException {
        write(record);
    }

    /**
     * Writes a batch of trade records atomically.
     *
     * <p>Default implementation delegates to {@link #write(TradeRecord)}
     * for each record. Implementations may override for batch I/O.</p>
     *
     * @param records the records to write; must not be null or empty
     */
    default void writeBatch(java.util.List<TradeRecord> records) {
        for (TradeRecord record : records) {
            write(record);
        }
    }

    /**
     * Flushes any buffered output to durable storage.
     *
     * <p>Called after each batch and during graceful shutdown.</p>
     */
    void flush();

    /**
     * Closes the writer and releases resources.
     *
     * <p>Flushes before closing. Idempotent.</p>
     */
    void close();
}
```

---

## 5. Class Details

### 5.1 AuditEventConsumer

The central event loop of the audit module. Runs on a dedicated single thread (`audit-consumer`).

```java
/**
 * Consumes matching-layer events and writes trade records.
 *
 * <p>In Topology A: drains events from an in-memory {@code SpscArrayQueue}
 * provided at construction time by {@code market-app}.
 * In Topology B/C: tails the matching-layer Chronicle Queue event log
 * via an independent tailer per shard, starting from the last watermark
 * position.</p>
 *
 * <p>The consumer filters for fill events ({@code ExecType.PARTIAL_FILL}
 * and {@code ExecType.FILL}) and writes a {@code TradeRecord} for each
 * side of the fill. Non-fill events (New, Cancelled, Rejected, Replace,
 * Expired) are skipped.</p>
 *
 * <p>Thread safety: single-threaded. Runs on the dedicated audit-consumer
 * thread. Never invoked from the matching thread.</p>
 */
public class AuditEventConsumer {

    // Topology A constructor
    private final java.util.function.Supplier<MatchingEvent> eventSource;
    private final TradeRecordWriter tradeRecordWriter;
    private final AuditEventLogWatermark watermark;
    private final AuditMetrics metrics;
    private final int batchSize;

    // Topology B/C constructor fields
    private final java.util.List<ShardTailerState> shards;
    private final AuditRecoveryCoordinator recoveryCoordinator;
    private final javax.sql.DataSource dataSource;

    private volatile boolean running;

    /**
     * Topology A constructor.
     *
     * @param eventSource  supplies the next event; returns null when no event is available.
     *                     Wraps SpscArrayQueue.poll() in Topology A.
     * @param tradeRecordWriter writes fill records to durable storage
     * @param watermark    durable watermark tracker; no-op in Topology A
     * @param metrics      audit-specific metrics counters
     * @param batchSize    number of events to process before advancing watermark
     */
    public AuditEventConsumer(
            java.util.function.Supplier<MatchingEvent> eventSource,
            TradeRecordWriter tradeRecordWriter,
            AuditEventLogWatermark watermark,
            AuditMetrics metrics,
            int batchSize) { /* ... */ }

    /**
     * Topology B/C constructor.
     *
     * @param shards               per-shard tailer state; one entry per matching shard
     * @param tradeRecordWriter    writes fill records to durable storage (JdbcTradeRecordWriter)
     * @param recoveryCoordinator  encapsulates startup catch-up logic
     * @param dataSource           JDBC DataSource for transactional commits
     * @param metrics              audit-specific metrics counters
     * @param batchSize            maximum events per shard per round-robin iteration
     */
    public AuditEventConsumer(
            java.util.List<ShardTailerState> shards,
            TradeRecordWriter tradeRecordWriter,
            AuditRecoveryCoordinator recoveryCoordinator,
            javax.sql.DataSource dataSource,
            AuditMetrics metrics,
            int batchSize) { /* ... */ }

    /**
     * Main event loop. Blocks until {@link #stop()} is called.
     *
     * <p>Topology A drain cycle:
     * <ol>
     *   <li>Poll up to {@code batchSize} events from the event source</li>
     *   <li>For each fill event, construct a TradeRecord and write it</li>
     *   <li>After the batch, flush the writer and advance the watermark</li>
     *   <li>If no events were available, yield briefly to avoid busy-spin</li>
     * </ol>
     * </p>
     *
     * <p>Topology B/C:
     * <ol>
     *   <li>Call {@code recoveryCoordinator.runCatchUp(shards)} synchronously</li>
     *   <li>Enter multi-shard round-robin live-tail loop</li>
     *   <li>For each shard, drain up to batchSize entries per iteration</li>
     *   <li>For each fill entry, call {@code processEventTransactionally}</li>
     *   <li>Handle corrupt entries via {@code handleCorruptEntry}</li>
     *   <li>If no shard had data, apply idle strategy</li>
     * </ol>
     * </p>
     */
    public void run() { /* ... */ }

    /**
     * Signals the event loop to drain remaining events and exit.
     *
     * <p>Called during graceful shutdown. The consumer drains any
     * remaining events, flushes the writer, advances the watermark,
     * and returns from {@link #run()}.</p>
     */
    public void stop() { /* ... */ }
}
```

**Topology B/C round-robin live-tail loop:**

```java
// Pseudocode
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

**Transactional event processing (Topology B/C):**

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
        // Log ERROR; transaction rolls back; tailer will re-deliver on restart
        metrics.incrementWriteErrors();
    }
}
```

**Topology A event processing logic:**

```java
private void processEvent(MatchingEvent event) {
    int execType = event.execType();

    if (execType != ExecType.PARTIAL_FILL.code()
            && execType != ExecType.FILL.code()) {
        return;
    }

    TradeRecord record = new TradeRecord(
        event.orderId(),
        extractInstrumentId(event),
        extractSide(event),
        event.fillPrice(),
        event.fillQuantity(),
        event.cumulativeQuantity(),
        event.leavesQuantity(),
        System.nanoTime()
    );

    tradeRecordWriter.write(record);
    metrics.incrementTradeRecordsWritten();
}
```

**Topology-specific event source wiring (in `market-app`):**

- **Topology A:** `eventSource = () -> spscAuditQueue.poll()` -- wraps the `SpscArrayQueue` that the matching thread enqueues events onto.
- **Topology B/C:** `shards` list is constructed by `market-app`, one `ShardTailerState` per matching shard. Each tailer is a Chronicle Queue `ExcerptTailer` owned exclusively by the audit consumer.

### 5.2 JdbcAuditEventLogWatermark

```java
/**
 * JDBC-backed watermark persistence for Topology B/C.
 *
 * <p>Stores the watermark position in the {@code audit_watermarks} PostgreSQL
 * table transactionally alongside the trade record INSERT. This guarantees
 * that a crash between the trade record write and the watermark update cannot
 * occur -- both succeed or both roll back together (AC-AU-03).</p>
 *
 * <p>On construction, reads the current watermark from the database. Returns
 * -1 if no row exists (new shard or first start -- catch-up begins from
 * position 0).</p>
 *
 * <p>Thread safety: accessed from the single {@code audit-consumer} thread
 * only. No synchronisation is required.</p>
 *
 * <p>{@link #advance(long)} updates in-memory state only. The physical write
 * is performed by {@link #persistInTransaction(Connection)} which must be
 * called within the open JDBC connection used for the trade record INSERT.
 * {@link #flush()} is a no-op because the watermark is always written
 * transactionally.</p>
 */
public class JdbcAuditEventLogWatermark implements AuditEventLogWatermark {

    private final javax.sql.DataSource dataSource;
    private final int shardId;
    private long currentPosition;

    public JdbcAuditEventLogWatermark(javax.sql.DataSource dataSource, int shardId) {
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
     *
     * <p>Must be called from within an active JDBC transaction (autoCommit=false)
     * by {@code AuditEventConsumer.processEventTransactionally}. The connection
     * is owned and committed by the caller.</p>
     *
     * @param conn an open JDBC connection with autoCommit=false
     * @throws java.sql.SQLException on JDBC error
     */
    public void persistInTransaction(java.sql.Connection conn) throws java.sql.SQLException {
        try (java.sql.PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO audit_watermarks (shard_id, position, updated_at) VALUES (?, ?, now()) " +
                "ON CONFLICT (shard_id) DO UPDATE SET position = ?, updated_at = now()")) {
            ps.setInt(1, shardId);
            ps.setLong(2, currentPosition);
            ps.setLong(3, currentPosition);
            ps.executeUpdate();
        }
    }

    /** No-op: watermark is written transactionally with the trade record. */
    @Override
    public void flush() { /* no-op */ }

    private long loadFromDb() {
        // SELECT position FROM audit_watermarks WHERE shard_id = ?
        // Returns -1 if no row exists
    }
}
```

**Transactional boundary:** `JdbcAuditEventLogWatermark.persistInTransaction(conn)` and the trade record `INSERT` in `JdbcTradeRecordWriter.writeInTransaction(conn, record)` are both executed within the same JDBC connection with `autoCommit=false`. The caller (`AuditEventConsumer.processEventTransactionally`) issues `conn.commit()` after both statements succeed, or rolls back if either throws. This single-transaction boundary satisfies Feature 015 AC-AU-03 and prevents any state where a trade record is written without an updated watermark (or vice versa).

### 5.3 AuditRecoveryCoordinator

```java
/**
 * Encapsulates the catch-up logic performed at startup in Topology B/C.
 *
 * <p>For each shard, reads the watermark position, positions the Chronicle
 * Queue tailer at {@code watermark + 1}, and drains all events from that
 * position to the current log tail. All fill events encountered during
 * catch-up are processed transactionally via
 * {@code AuditEventConsumer.processEventTransactionally} (same path as
 * live-tail).</p>
 *
 * <p>Retention gap handling: if the watermark position predates the earliest
 * available Chronicle Queue segment (log segments have been trimmed beyond
 * the watermark), the coordinator logs an ERROR with the gap range, increments
 * {@code audit.watermark.gap.total}, and resumes from the earliest available
 * position. Fills in the gap are permanently absent from
 * {@code market_trade_records}; the operator must investigate for compliance.</p>
 *
 * <p>Thread safety: this class has no thread of its own. It is called
 * synchronously from the {@code audit-consumer} thread inside
 * {@code AuditEventConsumer.run()} before the live-tail loop begins. No
 * synchronisation is required.</p>
 *
 * <p>Constructor dependencies: requires an {@code AuditEventConsumer} reference
 * (to call {@code processEventTransactionally} for catch-up entries), an
 * {@code AuditMetrics} reference for counters, and the configured
 * {@code maxConsecutiveCorrupt} threshold.</p>
 */
public class AuditRecoveryCoordinator {

    private final AuditEventConsumer consumer;
    private final AuditMetrics metrics;
    private final int maxConsecutiveCorrupt;

    public AuditRecoveryCoordinator(
            AuditEventConsumer consumer,
            AuditMetrics metrics,
            int maxConsecutiveCorrupt) { /* ... */ }

    /**
     * For each shard, drains the Chronicle Queue event log from
     * (watermark + 1) to the current tail. Emits structured log events
     * {@code AUDIT_CATCHUP_STARTED} and {@code AUDIT_CATCHUP_COMPLETE}.
     *
     * @param shards per-shard state list; mutated in place (tailer position advanced)
     */
    public void runCatchUp(java.util.List<ShardTailerState> shards) { /* ... */ }
}
```

**Catch-up sequence (per shard):**

```
read watermark from audit_watermarks (via JdbcAuditEventLogWatermark.lastCommittedPosition())
compute resumePosition = watermark + 1
tailer.moveToIndex(resumePosition)
if resumePosition < earliestAvailableSegment:
    log ERROR (gap range: shard, expected-position, earliest-available, gap-count)
    increment audit.watermark.gap.total
    resume from earliestAvailable
drain tailer from resumePosition to current tail:
    for each entry:
        if fill event: consumer.processEventTransactionally(shard, event, index)
        else: skip, increment audit.catchup.events.processed
emit AUDIT_CATCHUP_COMPLETE log event
```

### 5.4 ShardTailerState

```java
/**
 * Per-shard value holder for the round-robin loop in AuditEventConsumer.
 *
 * <p>{@code consecutiveCorrupt} is an {@code int[]} of length 1 rather
 * than a plain {@code int} to allow mutation inside the record context
 * without replacing the record reference.</p>
 *
 * <p>Thread safety: all fields read/written by the {@code audit-consumer}
 * thread only. {@code ExcerptTailer} is not thread-safe and must not be
 * shared across threads.</p>
 */
record ShardTailerState(
    int shardId,
    net.openhft.chronicle.queue.ExcerptTailer tailer,
    JdbcAuditEventLogWatermark watermark,
    int[] consecutiveCorrupt       // single-element; mutated in round-robin loop
) {}
```

### 5.5 FileAuditEventLogWatermark

```java
/**
 * File-based watermark persistence.
 *
 * <p>Stores the watermark position as a single long value in a small
 * metadata file. Uses atomic rename (write to temp, rename to target)
 * to prevent corruption.</p>
 *
 * <p>File path: {@code {audit.watermark-dir}/shard-{shardId}.watermark}</p>
 *
 * <p>In Topology A, this class is not instantiated -- watermark tracking
 * is unnecessary because events are consumed from an in-memory queue
 * with no persistence. Retained for backward compatibility with embedded
 * test environments and the Topology A path.</p>
 */
public class FileAuditEventLogWatermark implements AuditEventLogWatermark {

    private final java.nio.file.Path watermarkFile;
    private long currentPosition;

    public FileAuditEventLogWatermark(java.nio.file.Path watermarkDir, int shardId) {
        this.watermarkFile = watermarkDir.resolve("shard-" + shardId + ".watermark");
        this.currentPosition = loadFromDisk(); // returns -1 if file does not exist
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
        persistToDisk();
    }

    @Override
    public void flush() { persistToDisk(); }

    private long loadFromDisk() { /* atomic read */ }
    private void persistToDisk() { /* write-to-temp + atomic rename */ }
}
```

### 5.6 TradeRecord

```java
/**
 * Immutable value representing one side of a trade.
 *
 * <p>Each matching-layer fill event produces two TradeRecord instances:
 * one for the aggressor (incoming order) and one for the resting order.
 * The two records share the same fill price and fill quantity but have
 * different orderId values.</p>
 *
 * <p>The orderId encodes the sessionId in its upper 16 bits, which
 * allows the trade record consumer to derive the session that
 * originated the order without requiring a session lookup.</p>
 */
public record TradeRecord(
    long orderId,
    int instrumentId,
    int side,            // 0=Buy, 1=Sell (SBE convention)
    long fillPrice,      // Fixed-point × 10⁹
    long fillQuantity,
    long cumulativeQuantity,
    long leavesQuantity,
    long timestampNanos  // System.nanoTime() at audit capture
) {}
```

**Note on two-sided recording:** A single `MatchingEvent` with `ExecType.FILL` or `ExecType.PARTIAL_FILL` represents one side of a match. The matching layer emits one event per side (aggressor and resting), so each fill naturally produces two events that reach the audit consumer. The `AuditEventConsumer` writes one `TradeRecord` per event -- no duplication logic is needed.

### 5.7 TradeRecordFormatter

```java
/**
 * Formats TradeRecord instances into the configured output representation.
 *
 * <p>Two formats are supported:
 * <ul>
 *   <li>{@code CSV}: comma-separated values, one line per record</li>
 *   <li>{@code JSON}: JSON Lines (one JSON object per line)</li>
 * </ul>
 *
 * <p>Pre-allocates a StringBuilder to avoid per-record heap allocation.
 * The StringBuilder is cleared and reused for each format call.</p>
 */
public class TradeRecordFormatter {

    public enum Format { CSV, JSON }

    private final Format format;
    private final StringBuilder buffer;

    public TradeRecordFormatter(Format format) {
        this.format = format;
        this.buffer = new StringBuilder(256);
    }

    /**
     * Formats the record and returns a reference to the internal buffer.
     *
     * <p>The returned CharSequence is valid only until the next call to
     * {@code format()}. Callers must consume or copy the content before
     * calling again.</p>
     */
    public CharSequence format(TradeRecord record) {
        buffer.setLength(0);
        switch (format) {
            case CSV  -> formatCsv(record);
            case JSON -> formatJson(record);
        }
        return buffer;
    }

    private void formatCsv(TradeRecord record) {
        buffer.append(record.orderId()).append(',')
              .append(record.instrumentId()).append(',')
              .append(record.side()).append(',');
        PriceScale.appendTo(buffer, record.fillPrice()).append(',')   // decimal, ADR 046
              .append(record.fillQuantity()).append(',')
              .append(record.cumulativeQuantity()).append(',')
              .append(record.leavesQuantity()).append(',')
              .append(record.timestampNanos());
    }

    private void formatJson(TradeRecord record) {
        buffer.append("{\"orderId\":").append(record.orderId())
              .append(",\"instrumentId\":").append(record.instrumentId())
              .append(",\"side\":").append(record.side())
              .append(",\"fillPrice\":\"");
        PriceScale.appendTo(buffer, record.fillPrice()).append('"')      // decimal string, ADR 046
              .append(",\"fillQuantity\":").append(record.fillQuantity())
              .append(",\"cumulativeQuantity\":").append(record.cumulativeQuantity())
              .append(",\"leavesQuantity\":").append(record.leavesQuantity())
              .append(",\"timestampNanos\":").append(record.timestampNanos())
              .append('}');
    }
}
```

### 5.8 FileTradeRecordWriter

```java
/**
 * Appends trade records to a rolling log file.
 *
 * <p>Output file path: {@code {audit.trade-record-dir}/trades-{date}.log}
 * Rolling: daily rotation, with optional max-file-size rotation.
 * Format: delegated to TradeRecordFormatter.</p>
 *
 * <p>Uses a BufferedWriter with explicit flush() calls after each batch.
 * The write() method appends the formatted record followed by a newline.
 * I/O errors are logged and counted via AuditMetrics but do not crash
 * the consumer thread -- the consumer continues processing events.</p>
 */
public class FileTradeRecordWriter implements TradeRecordWriter {

    private final java.nio.file.Path outputDir;
    private final TradeRecordFormatter formatter;
    private java.io.BufferedWriter writer;

    public FileTradeRecordWriter(
            java.nio.file.Path outputDir,
            TradeRecordFormatter.Format format) {
        this.outputDir = outputDir;
        this.formatter = new TradeRecordFormatter(format);
    }

    @Override
    public void write(TradeRecord record) {
        CharSequence formatted = formatter.format(record);
        try {
            ensureWriter();
            writer.append(formatted);
            writer.newLine();
        } catch (java.io.IOException e) {
            // Log error via SLF4J; increment audit.write.errors counter
        }
    }

    @Override
    public void flush() {
        try {
            if (writer != null) writer.flush();
        } catch (java.io.IOException e) {
            // Log error
        }
    }

    @Override
    public void close() {
        flush();
        try {
            if (writer != null) writer.close();
        } catch (java.io.IOException e) {
            // Log error
        }
    }

    private void ensureWriter() throws java.io.IOException {
        // Opens or rotates the output file based on date/size
    }
}
```

### 5.9 JdbcTradeRecordWriter

```java
/**
 * Writes trade records to {@code market_trade_records} via JDBC.
 *
 * <p>Used in Topology B/C. The key method is
 * {@link #writeInTransaction(Connection, TradeRecord)}, which uses the
 * caller's open connection to issue an idempotent INSERT:
 *
 * <pre>
 * INSERT INTO market_trade_records
 *     (shard_id, seq_no, order_id, instrument_id, side,
 *      fill_price, fill_qty, cum_qty, leaves_qty, timestamp_nanos)
 * VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
 * ON CONFLICT (shard_id, seq_no) DO NOTHING
 * </pre>
 *
 * <p>{@code fill_price} is {@code DECIMAL(19, 9)}: the price exactly, written from
 * {@code PriceScale.toBigDecimal} (ADR 046).</p>
 *
 * <p>The {@code seq_no} is the Chronicle Queue index for the entry, which is
 * monotonically increasing per shard and unique. This satisfies the idempotency
 * requirement (AC-AU-10): a re-delivered entry after a crash or rolling restart
 * produces a conflict that is silently ignored.</p>
 *
 * <p>Thread safety: called from the {@code audit-consumer} thread only. No
 * synchronisation required.</p>
 */
public class JdbcTradeRecordWriter implements TradeRecordWriter {

    private final javax.sql.DataSource dataSource;

    public JdbcTradeRecordWriter(javax.sql.DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void write(TradeRecord record) {
        // Non-transactional fallback -- not used in the normal Topology B/C path.
        // Obtains its own connection and commits immediately.
    }

    @Override
    public void writeInTransaction(java.sql.Connection conn, TradeRecord record)
            throws java.sql.SQLException {
        // Uses the caller's connection -- called from within the open transaction
        // in AuditEventConsumer.processEventTransactionally.
    }

    @Override public void flush() { /* no-op: JDBC commits are per-transaction */ }
    @Override public void close() { /* no-op: DataSource manages connection lifecycle */ }
}
```

### 5.10 AuditMetrics

```java
/**
 * Off-heap counter references for audit-specific metrics.
 *
 * <p>Counter slots are claimed at startup from the shared
 * CountersManager (wired by market-app). The AuditEventConsumer
 * thread increments these counters directly.</p>
 *
 * <p>In metrics-disabled mode, this class is a no-op stub:
 * all increment methods are empty.</p>
 */
public class AuditMetrics {

    private final boolean enabled;
    // Existing counter slot IDs
    private int tradeRecordsWrittenSlot;
    private int eventsProcessedSlot;
    private int eventsSkippedSlot;
    private int writeErrorsSlot;
    private int watermarkAdvancesSlot;
    // Feature 015 counter slot IDs
    private int corruptEntriesSlot;
    private int watermarkGapSlot;
    private int catchupEventsProcessedSlot;
    // Per-shard lag gauge slots (claimed per shard at startup)

    /** No-op constructor for metrics-disabled mode. */
    public AuditMetrics() { this.enabled = false; }

    /** Active constructor: claims counter slots from the shared manager. */
    public AuditMetrics(/* CountersManager reference passed from market-app */) {
        this.enabled = true;
        // Claim slots
    }

    public void incrementTradeRecordsWritten() { /* ... */ }
    public void incrementEventsProcessed()     { /* ... */ }
    public void incrementEventsSkipped()       { /* ... */ }
    public void incrementWriteErrors()         { /* ... */ }
    public void incrementWatermarkAdvances()   { /* ... */ }
    public void incrementCorruptEntries()      { /* ... */ }
    public void incrementWatermarkGap()        { /* ... */ }
    public void incrementCatchupEventsProcessed() { /* ... */ }
}
```

---

## 6. Configuration

All configuration is external to `market-audit`. Properties are read by `market-app` and injected into audit components at construction time.

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `market.audit.enabled` | boolean | `true` | Enable/disable the audit consumer thread |
| `market.audit.trade-record-dir` | string | `./data/audit/trades` | Directory for trade record output files (Topology A) |
| `market.audit.watermark-dir` | string | `./data/audit/watermarks` | Directory for watermark metadata files (`FileAuditEventLogWatermark`; Topology A / test path only) |
| `market.audit.watermark.store-type` | `FILE` \| `JDBC` | `JDBC` (Topology B/C), `FILE` (Topology A) | Selects the `AuditEventLogWatermark` implementation wired by `market-app` |
| `market.audit.format` | `CSV` \| `JSON` | `CSV` | Trade record output format (Topology A) |
| `market.audit.batch-size` | int | `256` | Number of events to process per shard per round-robin iteration before yielding |
| `market.audit.idle-strategy` | `YIELD` \| `SLEEP` | `YIELD` | Strategy when no events are available: `YIELD` calls `Thread.yield()`, `SLEEP` sleeps for 1 ms |
| `market.audit.ha.max-consecutive-corrupt-entries` | integer | `3` | Number of consecutive corrupt Chronicle Queue entries before FATAL + process exit |
| `market.persistence.audit-log-retention-days` | integer | (none; logs retained indefinitely if absent) | Event log retention period; governs how far back a watermark gap can be recovered |

**Topology-dependent behavior:**

| Topology | Event Source | Watermark Implementation | Trade Record Writer | Notes |
|----------|-------------|--------------------------|--------------------|----|
| A (single process) | `SpscArrayQueue` from matching thread | No-op (not instantiated) | `FileTradeRecordWriter` | Events may be dropped if queue overflows (counted by `queue.audit.overflow`) |
| B/C (multi-process) | Chronicle Queue event log tailer per shard | `JdbcAuditEventLogWatermark` | `JdbcTradeRecordWriter` | Catches up from watermark on restart; no events are lost; watermark + trade record committed in one transaction |

---

## 7. Metrics

Metrics exposed by the audit module. Counter slots are owned by `AuditMetrics` and read by the `MetricsReporter` thread in `market-app`.

| Metric Name | Type | Tags | Description |
|-------------|------|------|-------------|
| `audit.trade_records.written.total` | Counter | — | Total trade records written since startup |
| `audit.events.processed.total` | Counter | — | Total matching events consumed (all types) |
| `audit.events.skipped.total` | Counter | — | Events skipped (non-fill events) |
| `audit.write.errors.total` | Counter | — | I/O errors writing trade records |
| `audit.watermark.advances.total` | Counter | — | Watermark advance operations since startup |
| `audit.watermark.position` | Gauge | `shardId` | Current watermark position per shard (Topology B/C only) |
| `audit.lag.events` | Gauge | `shardId` | Difference between event log tail and watermark position (Topology B/C only) |
| `audit.corrupt.entries.total` | Counter | — | Total corrupt Chronicle Queue entries encountered (Topology B/C) |
| `audit.watermark.gap.total` | Counter | — | Times watermark fell before earliest retained log segment (Topology B/C) |
| `audit.catchup.events.processed` | Counter | — | Events processed during catch-up phase since last restart (Topology B/C) |
| `audit.shard.lag.events` | Gauge | `shardId` | Per-shard distance between tailer index and log tail (Topology B/C) |
| `queue.audit.overflow` | Counter | — | Events dropped due to audit queue full (Topology A only; incremented by matching thread) |

Structured log events emitted by the audit consumer:

| `event` value | Level | Description |
|---------------|-------|-------------|
| `AUDIT_WATERMARK_ADVANCED` | DEBUG | Watermark advanced to a new position |
| `AUDIT_CATCHUP_STARTED` | INFO | Audit consumer starting catch-up from watermark position (per shard) |
| `AUDIT_CATCHUP_COMPLETE` | INFO | All shards caught up to event log tail; entering live-tail mode |
| `AUDIT_WATERMARK_GAP` | ERROR | Watermark position before earliest available segment; gap range logged |
| `AUDIT_CORRUPT_ENTRY` | WARN | Single corrupt Chronicle Queue entry encountered; skipping |
| `AUDIT_CORRUPT_FATAL` | ERROR | Consecutive corrupt count exceeded threshold (immediately before `System.exit(1)`) |
| `AUDIT_WRITE_ERROR` | ERROR | I/O error writing trade record; entry not lost (re-delivered on tailer replay) |
| `AUDIT_SHUTDOWN_COMPLETE` | INFO | Consumer drained and shut down cleanly |

---

## 8. Module Dependencies

### Compile-time

| Dependency | Module | Types Used |
|-----------|--------|------------|
| `market-api` | `com.soliscode.market.api` | `MatchingEvent`, `EventType`, `ExecType` |

### Runtime-only (provided by `market-app`)

| Dependency | When | Purpose |
|-----------|------|---------|
| Chronicle Queue | Topology B/C (`market.persistence.enabled=true`) | Event log tailer for consuming matching-layer events |
| Agrona `CountersManager` | `market.metrics.enabled=true` | Off-heap counter slots for audit metrics |
| SLF4J + Log4j2 | Always | Structured logging (async appender) |
| JDBC `DataSource` (HikariCP + PostgreSQL) | Topology B/C | `JdbcAuditEventLogWatermark` and `JdbcTradeRecordWriter` |

### Not depended on

| Module | Reason |
|--------|--------|
| `market-transport` | Audit does not encode/decode; event source is injected |
| `market-session` | No session-layer interaction |
| `market-matching` | Audit reads events only; no coupling to matching internals |
| `market-sequencer` | Audit consumes the event log, not the command log |

---

## 9. Data Flow

### Topology A (Single Process)

```mermaid
sequenceDiagram
    participant MT as Matching Thread
    participant AQ as SpscArrayQueue (audit)
    participant AC as AuditEventConsumer
    participant TRW as TradeRecordWriter
    participant FS as File System

    MT->>AQ: offer(MatchingEvent) [fill events]
    Note over AQ: If full: event dropped,<br/>queue.audit.overflow incremented
    AC->>AQ: poll()
    AC->>AC: Filter: ExecType PARTIAL_FILL or FILL only
    AC->>TRW: write(TradeRecord)
    TRW->>FS: append to trades-{date}.log
```

### Topology B/C — Startup (Catch-Up)

```mermaid
sequenceDiagram
    participant AC as AuditEventConsumer (audit-consumer thread)
    participant ARC as AuditRecoveryCoordinator
    participant WM as JdbcAuditEventLogWatermark
    participant CQ as Chronicle Queue Event Log
    participant DB as PostgreSQL

    AC->>ARC: runCatchUp(shards)
    ARC->>WM: lastCommittedPosition()
    WM->>DB: SELECT position FROM audit_watermarks WHERE shard_id = ?
    ARC->>CQ: tailer.moveToIndex(watermark + 1)
    Note over ARC: If watermark before earliest segment:<br/>log AUDIT_WATERMARK_GAP ERROR<br/>resume from earliest available
    ARC->>CQ: drain entries to current tail
    ARC->>DB: processEventTransactionally (INSERT trade record + UPDATE watermark in one tx)
    Note over ARC: Emit AUDIT_CATCHUP_COMPLETE
    AC->>AC: enter live-tail round-robin loop
```

### Topology B/C — Live Tail (Steady State)

```mermaid
sequenceDiagram
    participant ML as Matching Layer Process
    participant CQ as Chronicle Queue Event Log
    participant AC as AuditEventConsumer (audit-consumer thread)
    participant DB as PostgreSQL

    ML->>CQ: EventLogWriter appends MatchingEvent
    AC->>CQ: tailer.readingDocument() [round-robin per shard]
    AC->>AC: Filter: ExecType PARTIAL_FILL or FILL only
    Note over AC: BEGIN JDBC transaction
    AC->>DB: INSERT INTO market_trade_records ... ON CONFLICT DO NOTHING
    AC->>DB: INSERT/UPDATE audit_watermarks
    Note over AC: COMMIT -- single transaction boundary
    AC->>AC: advance in-memory watermark
```

### Graceful Shutdown

During graceful shutdown (step 8 in the shutdown sequence), the audit consumer:

1. Receives a `stop()` signal from `market-app` (via `volatile boolean running`)
2. Finishes the current round-robin iteration
3. For each shard: drains remaining entries, commits the final JDBC transaction
4. Closes the JDBC connection
5. Emits `AUDIT_SHUTDOWN_COMPLETE` structured log event
6. Returns from `run()`

### Recovery (Topology B/C)

On restart, the audit consumer:

1. `JdbcAuditEventLogWatermark` reads `lastCommittedPosition()` from `audit_watermarks` in the database
2. `AuditRecoveryCoordinator.runCatchUp` positions each shard's Chronicle Queue tailer at `lastCommittedPosition + 1`
3. Handles retention gaps: if the resume position is before the earliest available segment, logs `AUDIT_WATERMARK_GAP` and resumes from the earliest available position
4. Drains all events from the resume position to the current tail (catch-up phase), calling `processEventTransactionally` for each fill event
5. Emits `AUDIT_CATCHUP_STARTED` and `AUDIT_CATCHUP_COMPLETE` structured log events
6. Enters live-tail mode

Because the Chronicle Queue event log is the authoritative audit source, the audit consumer can always recover from any downtime -- even if it exits before fully draining its queue. `JdbcTradeRecordWriter` skips a record whose (shard, event-log index) is already in `market_trade_records`, so re-delivered entries are not duplicated (T-0296; before, the consumer wrote every record with shard 0 and sequence 0, so all but the first were dropped).

---

## 10. Database Schema

The audit module requires the following tables, created by `market-app`'s Flyway migration `V9__jdbc_tables_portable.sql` (T-0296; no migration created them before). The SQL below is the original design; see V9 for the tables as created:

```sql
-- V5__add_audit_watermarks.sql (or next available version)
CREATE TABLE audit_watermarks (
    shard_id   INTEGER     NOT NULL PRIMARY KEY,
    position   BIGINT      NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Ensure idempotent insert key exists on trade records table.
ALTER TABLE market_trade_records
    ADD COLUMN IF NOT EXISTS shard_id INTEGER,
    ADD COLUMN IF NOT EXISTS seq_no   BIGINT;

ALTER TABLE market_trade_records
    DROP CONSTRAINT IF EXISTS market_trade_records_shard_seq_uq;

ALTER TABLE market_trade_records
    ADD CONSTRAINT market_trade_records_shard_seq_uq
    UNIQUE (shard_id, seq_no);
```

The `seq_no` is the Chronicle Queue index for the entry -- monotonically increasing per shard and unique. This is the idempotency key for duplicate detection on rolling restart.

---

## 11. Design Notes

### 11.1 Why a separate TradeRecord type instead of passing MatchingEvent directly

`MatchingEvent` is a flyweight interface that may be backed by a `DirectBuffer` in Topology B/C. The flyweight is valid only until the next read from the tailer. `TradeRecord` is an immutable Java record that captures the relevant fields for durable writing. This decouples the audit output format from the wire format and makes batching safe.

### 11.2 Why the watermark is per-shard

Each matching shard has its own Chronicle Queue event log. The audit consumer maintains one tailer and one watermark per shard. This allows shards to make independent progress and prevents a slow shard from blocking watermark advancement on other shards.

### 11.3 Why Topology A uses SpscArrayQueue with drop-on-overflow

The audit layer is explicitly off-critical-path. In Topology A, the matching thread must never block. If the audit queue is full, the event is dropped and counted. This is acceptable because Topology A is intended for development and testing, not production. In Topology B/C, Chronicle Queue provides durable buffering and no events are lost.

### 11.4 Why no dependency on market-transport

The audit consumer does not need to decode events -- it receives them either as in-memory object references (Topology A) or via a Chronicle Queue tailer that is wired by `market-app`. The event source is injected at construction time, keeping the module independent of transport and codec details.

### 11.5 Thread model

The audit consumer runs on a single dedicated thread named `audit-consumer`. It is never created when `market.audit.enabled=false`. In Topology B/C with multiple matching shards, the single thread round-robins across shard tailers. Each shard's watermark is advanced independently.

### 11.6 Transactional boundary for Feature 015 (AC-AU-03)

The core correctness guarantee of the Topology B/C path is that the trade record INSERT and the watermark UPDATE are committed atomically in a single JDBC transaction. If the process is killed between these two operations, the transaction rolls back. On restart, the tailer is repositioned to the last committed watermark; the re-delivered entry produces a `DO NOTHING` conflict and is harmlessly skipped. This design satisfies Feature 015 AC-AU-03 and eliminates any possibility of a committed trade record without an updated watermark (or vice versa).

### 11.7 JdbcAuditEventLogWatermark advance() semantics

`advance(long position)` updates the in-memory `currentPosition` field only. The physical write to `audit_watermarks` is performed exclusively by `persistInTransaction(conn)`, which is called from within the JDBC transaction in `AuditEventConsumer.processEventTransactionally`. Callers must not call `advance()` before `persistInTransaction()` succeeds and the transaction commits -- the ordering enforced in `processEventTransactionally` is: (1) write trade record, (2) persist watermark, (3) commit, (4) advance in-memory position. This ordering ensures `lastCommittedPosition()` only reflects what has been durably committed to the database.

### 11.8 AuditRecoveryCoordinator constructor dependencies

`AuditRecoveryCoordinator` is constructed before `AuditEventConsumer.run()` is called (both are wired in `market-app`). It holds a reference to the `AuditEventConsumer` instance to call `processEventTransactionally` during catch-up, using the same transactional code path as live-tail. This avoids duplicating the transactional logic. The `market-app` wiring creates `AuditMetrics` first, then `JdbcAuditEventLogWatermark` per shard, then `ShardTailerState` per shard, then `AuditRecoveryCoordinator`, then `AuditEventConsumer`.

### 11.9 Corrupt entry handling

On encountering a corrupt Chronicle Queue entry, the consumer logs a WARN, increments `audit.corrupt.entries.total`, skips the entry (advances the tailer by 1 index), and resets the consecutive counter. If `maxConsecutiveCorrupt` (default 3) consecutive corrupt entries are encountered, the consumer logs FATAL and calls `System.exit(1)` -- this condition indicates disk corruption or log file damage that requires operator intervention.

### 11.10 Relationship to Feature 010 (Observability)

The audit consumer emits structured log events following the JSON Lines format defined in Feature 010. These events are written via SLF4J/Log4j2 on the audit-consumer thread (not the matching thread), consistent with the thread constraint that prohibits logging on the matching thread. `AuditMetrics` counter slots are read by the `MetricsReporter` bridge (T9) defined in Feature 010.

### 11.11 Trade record regulatory context

The audit trail provides nanosecond-precision timestamps at the audit capture point. Combined with timestamps from other layers (session-layer `TransactTime`, matching-layer sequence numbers), this supports regulatory audit trail requirements (CAT / MiFID II RTS 25). The `TradeRecord` captures the orderId, which encodes the sessionId in its upper 16 bits, enabling session-level attribution without a join.

---

## Change Log

| Version | Date | Change | Reason |
|---------|------|--------|--------|
| 2 | 2026-03-18 | Added `JdbcAuditEventLogWatermark` to class inventory and §5.2 with full contract, constructor dependencies, `persistInTransaction` method, and transactional boundary documentation | AL-14: class was missing from inventory despite being specified in Feature 015 |
| 2 | 2026-03-18 | Added `AuditRecoveryCoordinator` to class inventory and §5.3 with full contract, catch-up sequence, constructor dependencies, and thread safety notes | AL-14: class was missing from inventory despite being specified in Feature 015 |
| 2 | 2026-03-18 | Added `ShardTailerState` to class inventory and §5.4 | Required by `AuditRecoveryCoordinator` and multi-shard `AuditEventConsumer` path introduced in Feature 015 |
| 2 | 2026-03-18 | Added `JdbcTradeRecordWriter` to class inventory and §5.9 with `writeInTransaction` override and idempotent INSERT contract | Feature 015 Topology B/C trade record path; was referenced in feature design but absent from module design |
| 2 | 2026-03-18 | Extended `AuditEventConsumer` class detail (§5.1) with Topology B/C constructor, round-robin live-tail pseudocode, and `processEventTransactionally` method | Feature 015 multi-shard round-robin loop was undocumented in module design |
| 2 | 2026-03-18 | Updated `TradeRecordWriter` interface contract (§4.2) to include `writeInTransaction(Connection, TradeRecord)` default method | Required by Feature 015 transactional watermark + trade record pattern |
| 2 | 2026-03-18 | Added §10 Database Schema section with Flyway migration SQL for `audit_watermarks` and idempotency constraint on `market_trade_records` | Feature 015 requires these tables; previously only in feature design, not module design |
| 2 | 2026-03-18 | Expanded package structure to include all new classes | Reflects the full Topology B/C class set |
| 2 | 2026-03-18 | Added Feature 015 metrics to §7 (`audit.corrupt.entries.total`, `audit.watermark.gap.total`, `audit.catchup.events.processed`, `audit.shard.lag.events`) and new structured log events | Feature 015 adds new observable signals not present in original design |
| 2 | 2026-03-18 | Expanded §6 Configuration with `market.audit.watermark.store-type` and `market.audit.ha.max-consecutive-corrupt-entries` keys and updated topology table | New config keys introduced by Feature 015 |
| 2 | 2026-03-18 | Added §9 Data Flow diagrams for Topology B/C startup (catch-up) and live-tail | Original design had only Topology A and generic Topology B/C diagrams; catch-up and transactional commit flow now shown explicitly |
| 2 | 2026-03-18 | Added Design Notes §11.6–§11.9 covering transactional boundary, `advance()` semantics, coordinator dependencies, and corrupt entry handling | Document the Feature 015 correctness invariants and construction order for implementers |
