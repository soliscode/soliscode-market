# Feature Implementation Design: 028 — Order Audit Trail

> Source: docs/system-design/features/028-order-audit-trail/
> Status: In scope, not yet designed

---

## Summary

Feature 028 introduces a nanosecond-precision, append-only order audit trail that captures every externally-visible order lifecycle event and writes a structured record to the `audit_order_events` relational table. Two canonical timestamps are captured: `receiptTimestampNs` at session-layer FIX message parse and `executionTimestampNs` at matching-layer command onset. Both flow through `MatchingCommand` and `MatchingEvent` SBE fields so the `AuditEventConsumer` can construct a complete, self-contained record from the matching event stream without side-channel lookups.

The five major design threads are:

1. **Clock abstraction** — `NanosecondClock` / `ControllableNanosecondClock` interfaces with `NanotimeAnchorClock` (production) and `ManualNanosecondClock` (test) implementations wired by `market-app`.
2. **SBE schema changes** — `MatchingCommand` grows from 72 to 144 bytes to carry `receiptTimestampNs` (8 bytes), and `clOrdId` (64 bytes fixed-length char array). `MatchingEvent` gains `receiptTimestampNs`, `executionTimestampNs`, `clOrdId`, and `cancelReasonCode` fields. The existing 2-byte padding area in `MatchingEvent` absorbs `cancelReasonCode` with no frame-size change.
3. **Session-layer rejection path** — the session layer emits `MutableAuditRejection` (implementing `AuditRejectionNotification`) directly to an MPSC rejection log for orders that fail pre-trade checks. These records have `executionTimestampNs=0`, `seqNo=0`, `shard_id=-1`.
4. **AuditEventConsumer extension** — the existing consumer is extended to drain matching-layer event log tailers (per shard) plus the MPSC rejection log in a single cooperative round-robin loop; `TradeRecordWriter` is replaced by `AuditRecordWriter`, which handles all `AuditOrderEvent` types. Feature 015 fill-only writes are subsumed.
5. **Compliance mode** — startup validation enforces clock-source and anchor-refresh constraints when `market.audit.compliance-mode` is `MIFID2_RTS25` or `CAT`; a background gap-detection job runs at configured intervals.

This feature extends (and subsumes) Feature 015's fill-only write path. All fills become one event type among many in the `audit_order_events` table.

---

## Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| SBE encoding of `clOrdId` in `MatchingCommand` | Fixed-length 64-byte char array inline in SBE schema. `MatchingCommand` grows from 72 to 144 bytes (72 original + 8 `receiptTimestampNs` + 64 `clOrdId`). Pre-allocated `UnsafeBuffer` of exact fixed size; zero allocation; consistent frame size for Chronicle Queue append alignment. | Variable-length data in SBE requires a var-data section with header overhead and breaks fixed-frame alignment used by the sequencer log. A 64-byte cap matches `clOrdId` field size in the FIX spec. Inline encoding avoids an off-buffer string pool with no production risk since the field is off the hot path. |
| `AuditEventConsumer` extension strategy | Extend the existing `AuditEventConsumer` to handle all event types. `TradeRecordWriter` becomes an `AuditRecordWriter` interface handling both fill events and all other `AuditOrderEvent` types. Single round-robin loop. Feature 028 subsumes Feature 015's fill-only writes. | A separate audit consumer would duplicate the watermark, tailer, and catch-up infrastructure without benefit. One consumer owns one database connection and one transactional write path — simpler failure and recovery reasoning. |
| `cancelReasonCode` derivation point | Add `cancelReasonCode uint8` field to `MatchingEvent` SBE schema using the existing 2-byte padding area (1 byte used, 1 byte remaining). Matching layer sets the code for every `Cancelled` event. No frame-size change. Also used by session layer for `ExecReport.Text` construction. | Deriving the cancel reason in the audit consumer from the originating command type would require the consumer to retain per-order command context, increasing consumer complexity and memory. Encoding directly in `MatchingEvent` makes each event self-describing. |
| Clock abstraction interface design | Interface split: `NanosecondClock` (read-only: `long currentTimeNs()`) and `ControllableNanosecondClock extends NanosecondClock` (adds `void setTime(long ns)` / `void advance(long ns)`). Single shared `NanotimeAnchorClock` instance injected into both session and matching threads. Implementations: `NanotimeAnchorClock` (production), `ManualNanosecondClock` (deterministic tests), `ScaledNanosecondClock` (faster-than-real-time replay). `market-app` wires the single production instance into both session and matching layer constructors. | Sharing one clock instance between session and matching preserves the `receiptTimestampNs <= executionTimestampNs` invariant under test control. The read-only / controllable split prevents production code from calling `setTime()`. |
| Type for session-layer rejection notifications | New `AuditRejectionNotification` interface in `market-api` (parallel to `MatchingEvent`), with `MutableAuditRejection` POJO implementing it in `market-session`. Session layer enqueues `MutableAuditRejection` instances to the shared MPSC rejection log. Audit consumer's round-robin loop includes the rejection queue with a dedicated handler. Follows the `MatchingEvent`/`MutableMatchingEvent` parallel interface+POJO pattern. | Preserves compile-time layer isolation: `market-session` never imports `market-matching` types. `market-audit` depends only on `market-api` interfaces. The session layer emits a single typed notification without knowing the audit store schema. |

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-api` | New interfaces and enums | Add `NanosecondClock`, `ControllableNanosecondClock`, `AuditRejectionNotification` interfaces; add `CancelReasonCode` enum; add `receiptTimestampNs`, `executionTimestampNs`, `clOrdId`, `cancelReasonCode` accessors to `MatchingCommand` and `MatchingEvent` interfaces |
| `market-transport` | SBE schema changes | `MatchingCommand` SBE: add `receiptTimestampNs` (int64) and `clOrdId` (char[64]) fields — total 144 bytes. `MatchingEvent` SBE: add `receiptTimestampNs` (int64), `executionTimestampNs` (int64), `clOrdId` (char[64]), `cancelReasonCode` (uint8) — existing 2-byte padding absorbs `cancelReasonCode`; frame grows by ~82 bytes. `UnsafeBuffer` pre-allocation sizes updated. |
| `market-matching` | Timestamp capture and cancel reason encoding | `InstrumentProcessor` captures `executionTimestampNs` once per command; copies `receiptTimestampNs` and `clOrdId` from `MatchingCommand` into each emitted `MatchingEvent`. `OrderManager` / `InstrumentProcessor` set `cancelReasonCode` on every `Cancelled` event. `MutableMatchingCommand` and `MutableMatchingEvent` gain new fields. |
| `market-session` | Receipt timestamp capture and rejection emission | `FIXTranslator` captures `receiptTimestampNs` from injected `NanosecondClock`; encodes it plus `clOrdId` in `MatchingCommand`. For orders failing pre-trade checks, constructs and enqueues `MutableAuditRejection` to shared MPSC rejection log. `NanotimeAnchorClock` (or configured alternative) injected at construction. |
| `market-audit` | Major extension | Replace `TradeRecordWriter` with `AuditRecordWriter`; replace `TradeRecord` with `AuditOrderEvent`; extend `AuditEventConsumer` to drain rejection log in round-robin; add `RejectionLogTailerState`; add `AuditOrderEventMapper` to construct audit records from both `MatchingEvent` and `AuditRejectionNotification`; add compliance mode startup validator and gap-detection job. Flyway migrations add `audit_order_events` and update `audit_watermarks`. |
| `market-app` | Clock wiring, rejection log wiring, compliance config | Construct `NanotimeAnchorClock` (or JNI clock) and inject into session and matching layers. Wire MPSC rejection log between session processes and `AuditEventConsumer`. Bind `market.audit.*` config properties. Add compliance startup validation hook. |

---

## SBE Wire Format Changes

### MatchingCommand SBE Schema (updated, 144 bytes)

The 7-byte padding at offset 65 in the current 72-byte layout is replaced by `receiptTimestampNs` (8 bytes), and `clOrdId` (64-byte fixed-length char array) is appended at offset 80.

```xml
<sbe:message name="MatchingCommand" id="1" description="Command from session to matching layer">
  <field name="commandType"        id="1"  type="uint8"    offset="0"/>
  <field name="sessionId"          id="2"  type="uint16"   offset="1"/>
  <field name="instrumentId"       id="3"  type="int32"    offset="3"/>
  <field name="orderId"            id="4"  type="int64"    offset="7"/>   <!-- was offset 7 -->
  <field name="side"               id="5"  type="uint8"    offset="15"/>
  <field name="orderType"          id="6"  type="uint8"    offset="16"/>
  <field name="accountId"          id="7"  type="int32"    offset="17"/>
  <field name="firmId"             id="12" type="int32"    offset="21"/>
  <field name="price"              id="8"  type="int64"    offset="25"/>
  <field name="stopPrice"          id="9"  type="int64"    offset="33"/>
  <field name="quantity"           id="10" type="int64"    offset="41"/>
  <field name="displayQuantity"    id="13" type="int64"    offset="49"/>
  <field name="minQuantity"        id="11" type="int64"    offset="57"/>
  <!-- NEW: receiptTimestampNs replaces the 7-byte padding at offset 65 -->
  <field name="receiptTimestampNs" id="14" type="int64"    offset="65"/>
  <!-- padding to 8-byte boundary: 1 byte at offset 73 -->
  <!-- NEW: clOrdId fixed 64-byte char array -->
  <field name="clOrdId"            id="15" type="char"     offset="80"   length="64"/>
  <!-- Total: 144 bytes -->
</sbe:message>
```

The 7 original padding bytes at offset 65 are replaced by `receiptTimestampNs` (8 bytes — absorbs 7 padding bytes and 1 byte of the first padding gap). One byte of alignment padding remains between offset 73 and the `clOrdId` field at offset 80.

The `UnsafeBuffer` pre-allocation in `SbeCodec` and `SequencerLogWriter` changes from 72 bytes to 144 bytes. `SequencerLogWriter` treats both new fields as opaque payload.

### MatchingEvent SBE Schema (updated)

`cancelReasonCode` (uint8) is added using 1 byte of the existing 2-byte padding at the end of the 52-byte frame. `receiptTimestampNs` (int64), `executionTimestampNs` (int64), and `clOrdId` (char[64]) are appended after the padding.

```xml
<sbe:message name="MatchingEvent" id="2" description="Event from matching layer to session layer">
  <field name="eventType"             id="1"  type="uint8"  offset="0"/>
  <field name="orderId"               id="2"  type="int64"  offset="1"/>
  <field name="execType"              id="3"  type="uint8"  offset="9"/>
  <field name="fillPrice"             id="4"  type="int64"  offset="10"/>
  <field name="fillQuantity"          id="5"  type="int64"  offset="18"/>
  <field name="leavesQuantity"        id="6"  type="int64"  offset="26"/>
  <field name="cumulativeQuantity"    id="7"  type="int64"  offset="34"/>
  <field name="eventSeqNo"            id="8"  type="int64"  offset="42"/>
  <!-- cancelReasonCode uses 1 byte of the original 2-byte padding at offset 50 -->
  <field name="cancelReasonCode"      id="9"  type="uint8"  offset="50"/>
  <!-- 1 byte padding at offset 51 -->
  <!-- NEW audit fields appended after original 52-byte boundary -->
  <field name="receiptTimestampNs"    id="10" type="int64"  offset="52"/>
  <field name="executionTimestampNs"  id="11" type="int64"  offset="60"/>
  <field name="clOrdId"               id="12" type="char"   offset="68"  length="64"/>
  <!-- Total: 132 bytes -->
</sbe:message>
```

The original 52-byte frame is preserved for forward/backward compatibility in the first 52 bytes. New fields occupy offsets 52–131. The `UnsafeBuffer` pre-allocation for `MatchingEvent` encoding changes from 52 to 132 bytes.

### cancelReasonCode Values

| Value | Name | Trigger |
|-------|------|---------|
| 0 | NONE | Non-cancel events; zero for all non-Cancelled execTypes |
| 1 | CLIENT_REQUEST | `commandType=CANCEL` or `commandType=CANCEL_REPLACE` producing a cancel |
| 2 | COD | `commandType=CANCEL_ALL` (cancel-on-disconnect) |
| 3 | GTD_EXPIRY | GTD expiry synthetic cancel command |
| 4 | KILL_SWITCH | `commandType=KILL_SWITCH_SESSION/FIRM/ACCOUNT` |
| 5 | STOP_TRIGGER | Stop order cancelled (e.g. no liquidity at trigger) |
| 6 | IOC_RESIDUAL | IOC unfilled residual |
| 7 | FOK_RESIDUAL | FOK cancelled because not fully fillable |
| 8 | MARKET_ORDER_NO_LIQUIDITY | Market order cancelled due to no opposing liquidity (configured mode) |
| 9 | COLLAR_BREACH | Market order cancelled due to collar price protection |
| 10 | AUCTION_CANCEL | Order cancelled during auction uncrossing |
| 11 | SMP_CANCEL | Self-match prevention cancel |
| 12 | BUST | Trade bust (Feature 022) |

---

## New Classes

### `NanosecondClock` (`com.soliscode.market.api`)

**Purpose:** Read-only nanosecond wall-clock abstraction. Consumed by `FIXTranslator` (session layer) and `InstrumentProcessor` (matching layer) for timestamp capture. Defined in `market-api` so both annotation-free modules can depend on it without importing implementation details.

**Module:** `market-api`

**Thread safety:** All implementations must be safe for concurrent read from multiple threads. `currentTimeNs()` must not allocate.

**Dependencies:** None (JDK only).

#### Key Methods

```java
public interface NanosecondClock {
    /**
     * Returns the current nanosecond-precision wall-clock time.
     * Implementations must not allocate heap objects per call.
     */
    long currentTimeNs();
}
```

#### State

None (interface).

---

### `ControllableNanosecondClock` (`com.soliscode.market.api`)

**Purpose:** Extension of `NanosecondClock` for test control. Allows deterministic time injection in unit tests without reaching the system clock.

**Module:** `market-api`

**Thread safety:** Implementations must document their threading contract.

**Dependencies:** Extends `NanosecondClock`.

#### Key Methods

```java
public interface ControllableNanosecondClock extends NanosecondClock {
    /** Set the clock to a specific nanosecond value. Test use only. */
    void setTime(long ns);
    /** Advance the clock by the given nanosecond offset. Test use only. */
    void advance(long deltaNs);
}
```

---

### `NanotimeAnchorClock` (`com.soliscode.market.app.clock`)

**Purpose:** Production `NanosecondClock` implementation using the nanotime anchor pattern. Periodically anchors `System.nanoTime()` against `System.currentTimeMillis()` to produce nanosecond wall-clock estimates with bounded drift. A single shared instance is wired by `market-app` and injected into both session and matching layer constructors.

**Module:** `market-app`

**Thread safety:** Thread-safe. `currentTimeNs()` performs a volatile read of the anchor pair. The background refresh thread performs a volatile write. No lock is held on the read path.

**Dependencies:** `NanosecondClock` from `market-api`.

#### Key Methods

```java
public class NanotimeAnchorClock implements NanosecondClock {

    /**
     * @param anchorRefreshIntervalMs interval between anchor refreshes (milliseconds)
     */
    public NanotimeAnchorClock(long anchorRefreshIntervalMs) { ... }

    /** Start the background anchor-refresh thread. Called from market-app startup. */
    public void start() { ... }

    /** Stop the background anchor-refresh thread. Called from market-app shutdown. */
    public void stop() { ... }

    /** Returns nanosecond wall-clock estimate: anchorWallNs + (System.nanoTime() - anchorNanoTime). */
    @Override
    public long currentTimeNs() { ... }
}
```

#### State

```java
// Volatile anchor pair — single writer (refresh thread), multiple readers
private volatile long anchorNanoTime;      // System.nanoTime() at last refresh
private volatile long anchorWallMs;        // System.currentTimeMillis() at last refresh
private final long anchorRefreshIntervalMs;
private volatile boolean running;
private Thread refreshThread;
```

The anchor refresh captures `currentTimeMillis()` and `nanoTime()` in a tight synchronized window to minimize co-capture jitter. `currentTimeNs()` computes `anchorWallMs * 1_000_000L + (System.nanoTime() - anchorNanoTime)` using a single volatile read of each field.

---

### `ManualNanosecondClock` (`com.soliscode.market.test` or test scope in `market-app`)

**Purpose:** Deterministic `ControllableNanosecondClock` for unit and integration tests. Returns the time last set via `setTime()` or `advance()`.

**Module:** Test scope in `market-app` (or a `market-test-support` module if created).

**Thread safety:** Not thread-safe; use only in single-threaded test contexts.

**Dependencies:** `ControllableNanosecondClock` from `market-api`.

#### Key Methods

```java
public class ManualNanosecondClock implements ControllableNanosecondClock {
    private long currentTimeNs;

    public ManualNanosecondClock(long initialNs) { this.currentTimeNs = initialNs; }

    @Override public long currentTimeNs() { return currentTimeNs; }
    @Override public void setTime(long ns) { this.currentTimeNs = ns; }
    @Override public void advance(long deltaNs) { this.currentTimeNs += deltaNs; }
}
```

---

### `AuditRejectionNotification` (`com.soliscode.market.api`)

**Purpose:** Interface for session-layer rejection events emitted directly to the audit consumer, bypassing the matching layer. Parallel to `MatchingEvent`. Defined in `market-api` so `market-session` (emitter) and `market-audit` (consumer) share the contract without coupling to each other's internals.

**Module:** `market-api`

**Thread safety:** Implementations may be mutable POJOs; the producing session thread writes before enqueue and the consuming audit thread reads after dequeue — no concurrent access.

**Dependencies:** None (JDK only).

#### Key Methods

```java
public interface AuditRejectionNotification {
    long orderId();
    int  sessionId();
    int  instrumentId();
    int  side();
    long receiptTimestampNs();
    long fillPrice();          // always 0 for rejections
    long fillQuantity();       // always 0 for rejections
    long leavesQuantity();     // always 0 for rejections
    long cumulativeQuantity(); // always 0 for rejections
    /** per-process monotonic counter for shard_id=-1 uniqueness */
    long rejectionSeqNo();
    String clOrdId();
    int accountId();
    /** Textual reject reason for ExecReport.Text; may be empty */
    String rejectText();
}
```

---

### `MutableAuditRejection` (`com.soliscode.market.session`)

**Purpose:** Mutable POJO implementing `AuditRejectionNotification`. Pre-allocated and reused by the session layer. Pooled or re-used per session to avoid per-order allocation.

**Module:** `market-session`

**Thread safety:** Single-writer (session thread), single-reader (audit consumer after dequeue). No synchronization required.

**Dependencies:** `AuditRejectionNotification` from `market-api`.

#### Key Methods

```java
public class MutableAuditRejection implements AuditRejectionNotification {
    // Mutable setters for each field
    public MutableAuditRejection setOrderId(long v) { ... return this; }
    public MutableAuditRejection setSessionId(int v) { ... return this; }
    public MutableAuditRejection setInstrumentId(int v) { ... return this; }
    public MutableAuditRejection setSide(int v) { ... return this; }
    public MutableAuditRejection setReceiptTimestampNs(long v) { ... return this; }
    public MutableAuditRejection setRejectionSeqNo(long v) { ... return this; }
    public MutableAuditRejection setClOrdId(String v) { ... return this; }
    public MutableAuditRejection setAccountId(int v) { ... return this; }
    public MutableAuditRejection setRejectText(String v) { ... return this; }
    // ... accessors from AuditRejectionNotification
}
```

#### State

All fields declared as primitive/String fields with package-private visibility. Object is reset between uses by calling all setters.

---

### `AuditOrderEvent` (`com.soliscode.market.audit`)

**Purpose:** Immutable value object representing one row in `audit_order_events`. Constructed by `AuditOrderEventMapper` from either a `MatchingEvent` or an `AuditRejectionNotification`. Not allocated on the hot path — the audit consumer thread is off-critical-path and allocation is acceptable.

**Module:** `market-audit`

**Thread safety:** Immutable; safe for any use after construction.

**Dependencies:** JDK `record` keyword only.

#### Key Methods

```java
public record AuditOrderEvent(
    int     shardId,
    long    eventSeqNo,
    long    orderId,
    long    seqNo,
    String  eventType,
    long    receiptTimestampNs,
    long    executionTimestampNs,
    int     instrumentId,
    int     side,
    long    fillPrice,
    long    fillQuantity,
    long    leavesQuantity,
    long    cumulativeQuantity,
    int     sessionId,
    String  clOrdId,
    int     accountId,
    String  cancelReasonCode,
    long    bustCorrectionRef,
    String  operatorId
) {}
```

---

### `AuditOrderEventMapper` (`com.soliscode.market.audit`)

**Purpose:** Converts `MatchingEvent` instances (from the Chronicle Queue event log) and `AuditRejectionNotification` instances (from the MPSC rejection log) into `AuditOrderEvent` records. Contains the `cancelReasonCode` derivation table mapping `MatchingEvent.cancelReasonCode()` wire values to string names. Also handles `TradeBust` and `TradeCorrect` event types when those matching event subtypes are introduced by Feature 022.

**Module:** `market-audit`

**Thread safety:** Stateless; all methods are pure functions. Safe for single-threaded audit consumer use.

**Dependencies:** `market-api` (`MatchingEvent`, `AuditRejectionNotification`, `ExecType`, `CancelReasonCode`).

#### Key Methods

```java
public class AuditOrderEventMapper {

    /**
     * Maps a MatchingEvent from the Chronicle Queue event log to an AuditOrderEvent.
     *
     * @param shardId   the matching shard id this event came from
     * @param event     the MatchingEvent
     * @return a fully populated AuditOrderEvent
     */
    public AuditOrderEvent fromMatchingEvent(int shardId, MatchingEvent event) { ... }

    /**
     * Maps a session-layer rejection notification to an AuditOrderEvent.
     * Sets shardId=-1, executionTimestampNs=0, seqNo=0.
     *
     * @param rejection the AuditRejectionNotification
     * @return a fully populated AuditOrderEvent with rejection sentinel values
     */
    public AuditOrderEvent fromRejection(AuditRejectionNotification rejection) { ... }
}
```

---

### `AuditRecordWriter` (`com.soliscode.market.audit`)

**Purpose:** Replaces the Feature 015 `TradeRecordWriter`. Writes `AuditOrderEvent` records to the `audit_order_events` table using idempotent upsert on `(shard_id, event_seq_no)`. Extends the transactional watermark pattern established in Feature 015.

**Module:** `market-audit`

**Thread safety:** Single-threaded (audit consumer thread only).

**Dependencies:** `market-api` (`AuditOrderEvent`), JDBC.

#### Key Methods

```java
public interface AuditRecordWriter {

    /**
     * Writes a single audit record.
     * Default (non-transactional) path — used in Topology A.
     */
    void write(AuditOrderEvent event);

    /**
     * Writes the audit record within an already-open JDBC connection/transaction.
     * Used in Topology B/C by AuditEventConsumer.processEventTransactionally().
     */
    default void writeInTransaction(java.sql.Connection conn, AuditOrderEvent event)
            throws java.sql.SQLException {
        write(event);
    }

    void flush();
    void close();
}
```

---

### `JdbcAuditRecordWriter` (`com.soliscode.market.audit`)

**Purpose:** JDBC implementation of `AuditRecordWriter`. Writes to `audit_order_events` using `INSERT ... ON CONFLICT (shard_id, event_seq_no) DO NOTHING` for idempotency (Rule AT-20).

**Module:** `market-audit`

**Thread safety:** Single-threaded.

**Dependencies:** JDBC, `AuditOrderEvent`.

#### Key Methods

```java
public class JdbcAuditRecordWriter implements AuditRecordWriter {

    public JdbcAuditRecordWriter(javax.sql.DataSource dataSource) { ... }

    @Override
    public void writeInTransaction(java.sql.Connection conn, AuditOrderEvent event)
            throws java.sql.SQLException {
        // INSERT INTO audit_order_events (...) VALUES (...)
        // ON CONFLICT (shard_id, event_seq_no) DO NOTHING
    }
    // ...
}
```

---

### `RejectionLogTailerState` (`com.soliscode.market.audit`)

**Purpose:** Value holder for the MPSC rejection log tailer used in `AuditEventConsumer`'s round-robin loop. Parallel to `ShardTailerState` but holds a reference to the rejection log transport rather than a Chronicle Queue `ExcerptTailer`.

**Module:** `market-audit`

**Thread safety:** Owned exclusively by the audit consumer thread.

**Dependencies:** `market-api` (`AuditRejectionNotification`).

#### Key Methods

```java
public record RejectionLogTailerState(
    java.util.function.Supplier<AuditRejectionNotification> rejectionSource,
    JdbcAuditEventLogWatermark watermark,
    int[] consecutiveErrors       // mutable, length-1 array
) {}
```

In Topology A the `rejectionSource` wraps `MpscArrayQueue.poll()`. In Topology B/C it wraps a Chronicle Queue tailer over the shared MPSC rejection Chronicle Queue.

---

### `AuditComplianceValidator` (`com.soliscode.market.audit`)

**Purpose:** Performs startup validation of clock and compliance mode configuration. Called synchronously from `AuditEventConsumer` constructor before any event processing. Throws `AuditConfigurationException` (a `RuntimeException`) if constraints are violated and the audit consumer should refuse to start.

**Module:** `market-audit`

**Thread safety:** Called once during startup from the audit consumer thread.

**Dependencies:** `market-api` (config enums), no Spring.

#### Key Methods

```java
public class AuditComplianceValidator {

    /**
     * Validates compliance-mode constraints at startup.
     *
     * @throws AuditConfigurationException if MIFID2_RTS25 + NANOTIME_ANCHOR + refresh > 1000 ms
     */
    public void validate(AuditConfig config) { ... }
}
```

---

### `AuditGapDetector` (`com.soliscode.market.audit`)

**Purpose:** Background job that queries `audit_order_events` for gaps in `event_seq_no` per shard. Active only when `compliance-mode != NONE`. Runs at `market.audit.compliance.gap-check-interval-ms`.

**Module:** `market-audit`

**Thread safety:** Runs on a dedicated low-priority background thread; reads database only; never writes.

**Dependencies:** JDBC, `AuditMetrics`.

#### Key Methods

```java
public class AuditGapDetector implements Runnable {

    public AuditGapDetector(javax.sql.DataSource dataSource,
                             AuditMetrics metrics,
                             long gapCheckIntervalMs) { ... }

    public void start() { ... }
    public void stop() { ... }

    @Override
    public void run() {
        // For each shard_id, query:
        //   SELECT a.event_seq_no + 1 AS gap_start
        //   FROM audit_order_events a
        //   WHERE NOT EXISTS (
        //     SELECT 1 FROM audit_order_events b
        //     WHERE b.shard_id = a.shard_id
        //       AND b.event_seq_no = a.event_seq_no + 1
        //   )
        // Log ERROR for each gap found; increment metrics.complianceGaps counter
    }
}
```

---

## Modified Classes

### `MatchingCommand` interface (`com.soliscode.market.api`)

**Changes:** Add two new accessor methods: `long receiptTimestampNs()` and `String clOrdId()` (returns at most 64 chars). Add Javadoc noting that `clOrdId()` is an audit field, not a matching-critical field; the matching engine does not read it.

### `MatchingEvent` interface (`com.soliscode.market.api`)

**Changes:** Add four new accessor methods: `long receiptTimestampNs()`, `long executionTimestampNs()`, `String clOrdId()`, and `int cancelReasonCode()`. Add `ExecType` constants `TRADE_BUST(7)` and `TRADE_CORRECT(8)` to `ExecType` enum for Feature 022 integration.

### `CancelReasonCode` enum — new in `com.soliscode.market.api`

**Changes:** New enum (listed above in SBE section). Wire values 0–12 match the `cancelReasonCode` uint8 values in `MatchingEvent` SBE.

### `MutableMatchingCommand` (`com.soliscode.market.matching`)

**Changes:** Add `long receiptTimestampNs` and `String clOrdId` fields with setters and accessors. Used by `InstrumentProcessor` when constructing synthetic commands (GTD, CoD, iceberg refill, stop trigger conversion) — sets `receiptTimestampNs` to `clock.currentTimeNs()` and `clOrdId` to empty string.

### `MutableMatchingEvent` (`com.soliscode.market.matching`)

**Changes:** Add `long receiptTimestampNs`, `long executionTimestampNs`, `String clOrdId`, and `int cancelReasonCode` fields with setters. `InstrumentProcessor.emitEvent()` copies these from the current command context.

### `InstrumentProcessor` (`com.soliscode.market.matching`)

**Changes:**
1. Accept `NanosecondClock clock` as constructor parameter.
2. At the start of each command dispatch, capture `long executionTimestampNs = clock.currentTimeNs()` once and store in a field for the duration of the command (satisfies Rule AT-2 — single timestamp per command, shared by all fill events from a sweep).
3. Copy `receiptTimestampNs` and `clOrdId` from the incoming `MatchingCommand` into each `MutableMatchingEvent` emitted.
4. Set `cancelReasonCode` on each `Cancelled` event by examining the originating command type. The mapping is:

```java
int deriveCancelReason(MatchingCommand cmd, ExecType execType) {
    if (execType != ExecType.CANCELLED) return CancelReasonCode.NONE.wireValue();
    return switch (CommandType.fromWire(cmd.commandType())) {
        case CANCEL, CANCEL_REPLACE -> CancelReasonCode.CLIENT_REQUEST.wireValue();
        case CANCEL_ALL             -> CancelReasonCode.COD.wireValue();
        case KILL_SWITCH_SESSION,
             KILL_SWITCH_FIRM,
             KILL_SWITCH_ACCOUNT    -> CancelReasonCode.KILL_SWITCH.wireValue();
        default -> deriveSyntheticCancelReason(cmd);   // GTD_EXPIRY, IOC_RESIDUAL, etc.
    };
}
```

IOC/FOK residual cancels, market order no-liquidity cancels, collar breaches, SMP cancels, and auction cancels are set by the specific code paths within `ClobMatchingEngine` / `AuctionManager` that emit the `Cancelled` event.

### `FIXTranslator` (`com.soliscode.market.session`)

**Changes:**
1. Accept `NanosecondClock clock` as constructor parameter.
2. Capture `receiptTimestampNs = clock.currentTimeNs()` at the start of `translateNewOrder()` / `translateCancel()` / `translateCancelReplace()`, before calling `PreTradeValidator`.
3. Encode `receiptTimestampNs` and `clOrdId` (from `Message.getString(ClOrdID.FIELD)`, trimmed to 64 chars) into the `MutableMatchingCommand` before enqueue.
4. When pre-trade validation fails (before `MatchingCommand` is produced), construct a `MutableAuditRejection` and enqueue it to the shared rejection log transport.

**Pre-trade rejection emission:**

```java
// In FIXTranslator, after PreTradeValidator.validate() returns non-null rejection
MutableAuditRejection rejection = auditRejectionPool.claim();
rejection
    .setOrderId(orderId)
    .setSessionId(sessionId)
    .setInstrumentId(instrumentId)
    .setSide(side)
    .setReceiptTimestampNs(receiptTimestampNs)
    .setRejectionSeqNo(rejectionSeqCounter.getAndIncrement())
    .setClOrdId(clOrdId)
    .setAccountId(accountId)
    .setRejectText(rejectionMessage);
rejectionLogTransport.send(rejection);
```

`auditRejectionPool` is a pre-allocated `MpscArrayQueue<MutableAuditRejection>` or simple pool; `rejectionSeqCounter` is a per-process `AtomicLong` ensuring unique `event_seq_no` values in the `shard_id=-1` space.

### `AuditEventConsumer` (`com.soliscode.market.audit`)

**Changes:** This is the primary modified class. The existing consumer (which writes `TradeRecord` for fills only) is extended to:

1. Replace `TradeRecordWriter` with `AuditRecordWriter`.
2. Replace `TradeRecord` with `AuditOrderEvent` (constructed via `AuditOrderEventMapper`).
3. Process all `ExecType` values (not just `PARTIAL_FILL` and `FILL`) from the matching event log.
4. Include `RejectionLogTailerState` in the round-robin source list for session-layer rejections.
5. Perform compliance mode startup validation via `AuditComplianceValidator`.
6. Handle `RECOVERY_FENCE` sentinel (skip orphan range per Rule AT-20).
7. Support per-batch flush based on `market.audit.store.batch-size` and `market.audit.store.flush-interval-ms`.

**Updated constructor (Topology B/C):**

```java
public AuditEventConsumer(
    List<ShardTailerState> matchingShards,
    RejectionLogTailerState rejectionLog,       // NEW
    AuditRecordWriter auditRecordWriter,         // replaces TradeRecordWriter
    AuditOrderEventMapper eventMapper,           // NEW
    AuditRecoveryCoordinator recoveryCoordinator,
    javax.sql.DataSource dataSource,
    AuditMetrics metrics,
    AuditConfig config,
    AuditComplianceValidator complianceValidator // NEW
) { ... }
```

**Updated round-robin loop:**

```java
// Pseudocode — Topology B/C live-tail loop
while (running) {
    boolean anyData = false;

    // Drain matching event log shards
    for (ShardTailerState shard : matchingShards) {
        try (DocumentContext dc = shard.tailer().readingDocument()) {
            if (!dc.isPresent()) continue;
            anyData = true;
            MatchingEvent event = decodeMatchingEvent(dc);
            if (isRecoveryFence(event)) {
                skipOrphanRange(shard, event);
                continue;
            }
            AuditOrderEvent auditEvent = eventMapper.fromMatchingEvent(shard.shardId(), event);
            batchBuffer.add(auditEvent);
            pendingWatermarks.put(shard.shardId(), dc.index());
            shard.consecutiveCorrupt()[0] = 0;
        } catch (CorruptEntryException e) {
            handleCorruptEntry(shard, e);
        }
    }

    // Drain session-layer rejection log
    AuditRejectionNotification rejection = rejectionLog.rejectionSource().get();
    if (rejection != null) {
        anyData = true;
        AuditOrderEvent auditEvent = eventMapper.fromRejection(rejection);
        batchBuffer.add(auditEvent);
        pendingWatermarks.put(-1, rejection.rejectionSeqNo());
    }

    // Flush batch if size or time threshold reached
    if (batchBuffer.size() >= config.batchSize()
            || (anyData && elapsedSinceLastFlush() >= config.flushIntervalMs())) {
        flushBatch();
    }

    if (!anyData) idleStrategy.idle();
}
```

**`flushBatch()` — single transaction:**

```java
private void flushBatch() throws SQLException {
    try (Connection conn = dataSource.getConnection()) {
        conn.setAutoCommit(false);
        for (AuditOrderEvent event : batchBuffer) {
            auditRecordWriter.writeInTransaction(conn, event);
        }
        // Update watermark for each source that contributed to this batch
        for (Map.Entry<Integer, Long> wm : pendingWatermarks.entrySet()) {
            watermarkForShard(wm.getKey()).persistInTransaction(conn);
        }
        conn.commit();
        // Advance in-memory watermarks after successful commit
        for (Map.Entry<Integer, Long> wm : pendingWatermarks.entrySet()) {
            watermarkForShard(wm.getKey()).advance(wm.getValue());
        }
        batchBuffer.clear();
        pendingWatermarks.clear();
        lastFlushTime = System.currentTimeMillis();
        metrics.incrementBatchesWritten(batchBuffer.size());
    } catch (SQLException e) {
        // Transaction rolls back; watermarks not advanced; batchBuffer retained for retry
        metrics.incrementWriteErrors();
        retryWithBackoff(e);
    }
}
```

### `AuditMetrics` (`com.soliscode.market.audit`)

**Changes:** Add counter slots for: `audit.audit_records.written.total`, `audit.rejections.written.total`, `audit.batches.written.total`, `audit.compliance.gaps.total`, `audit.clock.refresh.failures.total`. Existing Feature 015 counters (`audit.corrupt.entries.total`, `audit.watermark.gap.total`, `audit.catchup.events.processed`, per-shard lag gauges) are retained.

### `ShardTailerState` (`com.soliscode.market.audit`)

**Changes:** Rename `watermark()` return type from `JdbcAuditEventLogWatermark` to `JdbcAuditEventLogWatermark` (unchanged), but add a `watermark(int shardId)` factory method. No structural change required since `JdbcAuditEventLogWatermark` already handles the `persistInTransaction` pattern. Minor: add `orphanRangeEnd` field to track the RECOVERY_FENCE orphan range end index per shard.

### Flyway Migrations

**New migration `V{N}__add_audit_order_events.sql`:**

```sql
-- Audit order events table (Feature 028)
CREATE TABLE audit_order_events (
    shard_id               INTEGER        NOT NULL,
    event_seq_no           BIGINT         NOT NULL,
    order_id               BIGINT         NOT NULL,
    seq_no                 BIGINT         NOT NULL,
    event_type             VARCHAR(20)    NOT NULL,
    receipt_timestamp_ns   BIGINT         NOT NULL,
    execution_timestamp_ns BIGINT         NOT NULL,
    instrument_id          INTEGER        NOT NULL,
    side                   CHAR(1)        NOT NULL,
    fill_price             BIGINT         NOT NULL,
    fill_quantity          BIGINT         NOT NULL,
    leaves_quantity        BIGINT         NOT NULL,
    cumulative_quantity    BIGINT         NOT NULL,
    session_id             INTEGER        NOT NULL,
    cl_ord_id              VARCHAR(64),
    account_id             INTEGER        NOT NULL,
    cancel_reason_code     VARCHAR(40),
    bust_correction_ref    BIGINT         NOT NULL DEFAULT 0,
    operator_id            VARCHAR(64),
    PRIMARY KEY (shard_id, event_seq_no)
);

CREATE INDEX idx_audit_order_events_order_id
    ON audit_order_events (order_id, event_seq_no);

CREATE INDEX idx_audit_order_events_instrument_time
    ON audit_order_events (instrument_id, execution_timestamp_ns);

CREATE INDEX idx_audit_order_events_event_type
    ON audit_order_events (event_type, execution_timestamp_ns);
```

Session-layer rejections use `shard_id=-1` and a per-process monotonic `event_seq_no`. The primary key `(shard_id=-1, event_seq_no)` is globally unique by construction.

The existing `audit_watermarks` table (Feature 015) requires an additional row for `shard_id=-1` (rejection log watermark). No schema change needed; the existing table handles arbitrary shard IDs.

---

## Data Flow

### Scenario: New Order → Fill (Topology A)

```
FIX Client
  |
  | NewOrderSingle (35=D)
  v
FIXTranslator (session thread)
  - clock.currentTimeNs() → receiptTimestampNs
  - build MutableMatchingCommand:
      clOrdId = "ORDER-123", receiptTimestampNs = T1
  - push to InProcessTransport (MpscArrayQueue)
  |
InstrumentProcessor (matching thread)
  - dequeue command
  - executionTimestampNs = clock.currentTimeNs() → T2 (T2 >= T1)
  - apply command: order accepted, emits MutableMatchingEvent
      execType=NEW, receiptTimestampNs=T1, executionTimestampNs=T2,
      clOrdId="ORDER-123", cancelReasonCode=0
  - push event to:
      (a) session SPSC → ExecutionReportBuilder → FIX ExecReport → FIX Client
      (b) SpscArrayQueue (audit queue, Topology A) → AuditEventConsumer
  |
AuditEventConsumer (audit-consumer thread)
  - poll SpscArrayQueue
  - AuditOrderEventMapper.fromMatchingEvent(0, event)
      → AuditOrderEvent(shardId=0, eventSeqNo=0 [Topology A], orderId=...,
                         seqNo=0, eventType="New", receiptTimestampNs=T1,
                         executionTimestampNs=T2, clOrdId="ORDER-123", ...)
  - batchBuffer.add(auditEvent)
  - on flush: FileAuditRecordWriter.write() (Topology A, no DB transaction)
```

### Scenario: New Order → Fill (Topology B/C)

```
FIX Client
  |
  | NewOrderSingle (35=D)
  v
FIXTranslator (session thread)
  - receiptTimestampNs = T1 (NanotimeAnchorClock.currentTimeNs())
  - build MutableMatchingCommand with receiptTimestampNs=T1, clOrdId
  - push to SocketTransport → SbeCodec encodes 144-byte frame
  |
Sequencer (SequencerProcessor thread)
  - assign seqNo=N
  - SequencerLogWriter appends SequencedCommand (8-byte header + 144-byte payload)
  - receiptTimestampNs and clOrdId treated as opaque payload
  |
InstrumentProcessor (matching thread)
  - SequencerLogTransport delivers SequencedCommand
  - executionTimestampNs = T2 (NanotimeAnchorClock.currentTimeNs())
  - apply command; emit MutableMatchingEvent with all fields
  - EventLogWriter appends to Chronicle Queue (eventSeqNo=E assigned after append)
  - push event to session SPSC (for ExecReport)
  |
AuditEventConsumer (audit-consumer thread, separate process or thread)
  - round-robin poll: Chronicle Queue tailer for shard 0
  - decode MatchingEvent; eventSeqNo=E
  - AuditOrderEventMapper.fromMatchingEvent(0, event) → AuditOrderEvent
  - batchBuffer.add(auditEvent); pendingWatermarks.put(0, E)
  - [on batch flush]
    BEGIN;
    INSERT INTO audit_order_events ... ON CONFLICT DO NOTHING;
    UPDATE audit_watermarks SET position=E WHERE shard_id=0;
    COMMIT;
    watermark.advance(E); batchBuffer.clear()
```

### Scenario: Session-Layer Rejection (Topology A or B/C)

```
FIX Client
  |
  | NewOrderSingle (35=D)
  v
FIXTranslator (session thread)
  - receiptTimestampNs = T1
  - PreTradeValidator.validate() → returns rejection (e.g. tick-size violation)
  - NO MatchingCommand produced
  - build MutableAuditRejection:
      orderId=..., sessionId=..., instrumentId=..., side=...,
      receiptTimestampNs=T1, rejectionSeqNo=S,
      clOrdId="ORDER-123", rejectText="Tick size violation"
  - rejectionLogTransport.send(rejection)
      Topology A: MpscArrayQueue.offer()
      Topology B/C: ChronicleQueue appender to shared rejection log
  - send FIX ExecReport ExecType=Rejected to client
  |
AuditEventConsumer (audit-consumer thread)
  - round-robin poll: rejection log tailer (Topology A: MpscArrayQueue.poll())
  - AuditOrderEventMapper.fromRejection(rejection)
      → AuditOrderEvent(shardId=-1, eventSeqNo=S, orderId=...,
                         seqNo=0, eventType="Rejected", receiptTimestampNs=T1,
                         executionTimestampNs=0, clOrdId="ORDER-123",
                         cancelReasonCode=null, ...)
  - [on flush] INSERT INTO audit_order_events (shard_id=-1, event_seq_no=S, ...)
```

### Scenario: Audit Consumer Batch Write with Watermark

```
AuditEventConsumer round-robin loop (single thread):

Iteration 1: poll shard 0 → event E1 (Fill)   → batchBuffer=[E1], pendingWm={0: idx1}
Iteration 2: poll shard 0 → event E2 (Fill)   → batchBuffer=[E1,E2], pendingWm={0: idx2}
Iteration 3: poll shard 1 → event E3 (New)    → batchBuffer=[E1,E2,E3], pendingWm={0:idx2, 1:idx3}
Iteration 4: poll rejection → rejection R1    → batchBuffer=[E1,E2,E3,R1], pendingWm={0:idx2, 1:idx3, -1:S1}
Iteration 5: batchSize=4 reached → flushBatch()

  BEGIN;
  INSERT INTO audit_order_events (shard_id=0, event_seq_no=E1.eventSeqNo, ...) ON CONFLICT DO NOTHING;
  INSERT INTO audit_order_events (shard_id=0, event_seq_no=E2.eventSeqNo, ...) ON CONFLICT DO NOTHING;
  INSERT INTO audit_order_events (shard_id=1, event_seq_no=E3.eventSeqNo, ...) ON CONFLICT DO NOTHING;
  INSERT INTO audit_order_events (shard_id=-1, event_seq_no=S1, ...) ON CONFLICT DO NOTHING;
  UPDATE audit_watermarks SET position=idx2  WHERE shard_id=0;
  UPDATE audit_watermarks SET position=idx3  WHERE shard_id=1;
  UPDATE audit_watermarks SET position=S1    WHERE shard_id=-1;
  COMMIT;

  watermarks advanced in memory; batchBuffer cleared; lastFlushTime updated
```

---

## Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.audit.clock.source` | `NANOTIME_ANCHOR`, `JNI_CLOCK_REALTIME` | `NANOTIME_ANCHOR` | Clock source for nanosecond timestamp capture. `JNI_CLOCK_REALTIME` requires a native library on the classpath. |
| `market.audit.clock.anchor-refresh-interval-ms` | integer >= 1 | `100` | Interval in milliseconds between nanotime anchor refreshes. Bounds maximum clock drift. Must be <= 1000 when `compliance-mode=MIFID2_RTS25` and clock source is `NANOTIME_ANCHOR`. |
| `market.audit.compliance-mode` | `NONE`, `MIFID2_RTS25`, `CAT` | `NONE` | Regulatory compliance mode. Activates additional startup validation and gap-detection job. |
| `market.audit.store.batch-size` | integer >= 1 | `100` | Number of audit records to accumulate before a batch write. Larger values improve throughput at the cost of increased watermark lag. |
| `market.audit.store.flush-interval-ms` | integer >= 1 | `50` | Maximum milliseconds before a partial batch is flushed, even if `batch-size` not yet reached. |
| `market.audit.ha.max-consecutive-corrupt-entries` | integer >= 1 | `3` | Number of consecutive corrupt event log entries before FATAL and process exit. |
| `market.audit.compliance.gap-check-interval-ms` | integer >= 1 | `60000` | Interval between gap-detection scans (active only when `compliance-mode != NONE`). |
| `market.persistence.audit-log-retention-days` | integer >= 1 | required | Event log retention period. Bounds maximum restorable catch-up window for the audit consumer. |

---

## Error Handling

| Error Condition | Handling | Response |
|----------------|----------|----------|
| DB connection lost during batch commit | Transaction rolls back; watermarks not advanced; consumer retries DB connection with exponential backoff; tailers hold position; re-processing on reconnect; idempotent upsert absorbs duplicates | Operator sees ERROR log; matching and session layers unaffected; audit backlog grows until reconnect |
| Single corrupt `EventLog` entry at log tail | WARN logged; entry skipped; consecutive-corrupt counter incremented; continue | Operator sees WARN; one event absent from audit trail; compliance alert if mode != NONE |
| Multiple consecutive corrupt entries exceeding threshold | FATAL logged; process exits; operator must investigate | Audit consumer stops; matching and session layers continue; gap grows until restart |
| `EventLog` retention period expired before audit consumer restart | ERROR logged with shard, expected position, earliest available, gap range; resume from earliest segment; gap counter incremented; compliance alert if mode != NONE | Operator sees ERROR; events in gap permanently absent; investigation required |
| Clock anchor refresh fails (background thread delayed) | Previously cached anchor remains in use; bounded drift up to refresh interval; no action beyond bounded drift | Timestamps remain approximately correct; drift bounded by refresh interval |
| `RECOVERY_FENCE` sentinel in `EventLog` | Identify orphan range [eventLogSafePosition, fenceIndex); skip events in range; continue from fence position | No duplicate records; no user-visible impact |
| Re-delivery of already-committed `(shard_id, event_seq_no)` | `ON CONFLICT DO NOTHING` silently discards duplicate; watermark advances normally | No user-visible impact; no duplicate in audit store |
| Compliance mode `MIFID2_RTS25` with nanotime anchor + refresh > 1000 ms | `AuditComplianceValidator` throws `AuditConfigurationException`; process refuses to start | Operator must correct configuration before audit consumer starts |
| Compliance mode `MIFID2_RTS25` with nanotime anchor (not JNI) | WARN logged at startup; process starts; operator informed of potential precision limitation | Operator informed; no forced exit |
| Gap detected in `event_seq_no` by gap-detection job | ERROR logged with shard identity and gap range; compliance alert counter incremented | Operator sees ERROR; no automatic remediation |
| Trade bust processed while audit consumer was down during original fill | Both events present in `EventLog`; replayed in order on restart; idempotent upsert handles original fill; TradeBust record written with correct `bustCorrectionRef` | Full audit trail intact |
| New shard added with no `audit_watermarks` row | Treated as new shard; resumes from earliest available log segment (position 0); watermark row inserted on first successful commit | INFO logged; no missed events unless segment 0 has been trimmed |
| Session teardown (CoD) cancel events after session SPSC discarded | Events arrive from `EventLog` normally via matching layer; `cancelReasonCode=COD` derived from command type; written to audit store | Cancelled records appear in audit store even for disconnected sessions |

---

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) | Notes |
|-------|----------------------|-----------|-------|
| AC-AT-01 | `FIXTranslator`, `InstrumentProcessor`, `AuditEventConsumer`, `JdbcAuditRecordWriter` | `translateNewOrder()`, command dispatch, `run()`, `writeInTransaction()` | New order → New event with both timestamps and `seqNo` |
| AC-AT-02 | `InstrumentProcessor`, `AuditOrderEventMapper`, `JdbcAuditRecordWriter` | Event emission loop, `fromMatchingEvent()`, `writeInTransaction()` | Both aggressor and resting fill events captured |
| AC-AT-03 | `InstrumentProcessor`, `AuditOrderEventMapper` | Fill event emission | `leavesQuantity=0` for final fill |
| AC-AT-04 | `InstrumentProcessor`, `AuditOrderEventMapper` | `deriveCancelReason()`, `fromMatchingEvent()` | `cancelReasonCode` non-zero for all Cancelled events |
| AC-AT-05 | `GtdExpiryMonitor`, `InstrumentProcessor`, `AuditOrderEventMapper` | Synthetic cancel command generation, `fromMatchingEvent()` | `execType=EXPIRED` mapped to `eventType=Expired` |
| AC-AT-06 | `FIXTranslator`, `AuditEventConsumer`, `JdbcAuditRecordWriter` | Pre-trade rejection path, `rejectionSource.get()`, `fromRejection()` | `executionTimestampNs=0`, `seqNo=0` in audit record |
| AC-AT-07 | `InstrumentProcessor`, `AuditOrderEventMapper` | `CANCEL_REPLACE` path, `fromMatchingEvent()` | `execType=REPLACE` → `eventType=Replace` |
| AC-AT-08 | `NanotimeAnchorClock`, `FIXTranslator`, `InstrumentProcessor` | `currentTimeNs()` called in session thread before matching thread | T1 (receipt) < T2 (execution) for the same clock instance |
| AC-AT-09 | `InstrumentProcessor` | `executionTimestampNs` captured once per command, before sweep | All fill events from same sweep share identical `executionTimestampNs` |
| AC-AT-10 | `AuditEventConsumer`, `AuditRecoveryCoordinator` | `runCatchUp()`, watermark-driven resume | Events during outage replayed from watermark; none omitted |
| AC-AT-11 | `JdbcAuditRecordWriter` | `INSERT ... ON CONFLICT (shard_id, event_seq_no) DO NOTHING` | Idempotent re-delivery silently discarded |
| AC-AT-12 | Feature 022 integration in `AuditOrderEventMapper` | `fromMatchingEvent()` for `execType=TRADE_BUST` | `bustCorrectionRef` and `operatorId` populated from event fields |
| AC-AT-13 | Feature 022 integration in `AuditOrderEventMapper` | `fromMatchingEvent()` for `execType=TRADE_CORRECT` | Original fill record immutable; new TradeCorrect record written |
| AC-AT-14 | `InstrumentProcessor` | `deriveCancelReason()` for `KILL_SWITCH_*` commands | `cancelReasonCode=KILL_SWITCH` in emitted `MatchingEvent` |
| AC-AT-15 | `InstrumentProcessor` | `deriveCancelReason()` for `CANCEL_ALL` command | `cancelReasonCode=COD` in emitted `MatchingEvent` |
| AC-AT-16 | `InstrumentProcessor`, `StopList`, `AuditOrderEventMapper` | Stop acceptance (New), trigger conversion (New), subsequent fill events | Two New records per stop trigger: one for acceptance, one for converted order |
| AC-AT-17 | `AuditEventConsumer`, `ShardTailerState` | Multi-shard round-robin, per-shard `shard_id` in `AuditOrderEvent` | Each shard's events have distinct `shard_id`; no cross-shard collision |
| AC-AT-18 | `NanotimeAnchorClock` | Background refresh thread, `anchorRefreshIntervalMs` | Drift bounded by anchor refresh interval + 2 ms tolerance |
| AC-AT-19 | `market-app` clock wiring | `@ConditionalOnProperty(market.audit.clock.source)` | JNI clock selected when `source=JNI_CLOCK_REALTIME`; nanotime anchor otherwise |
| AC-AT-20 | `AuditComplianceValidator` | `validate()` — refuses to start | Exception thrown when `MIFID2_RTS25` + NANOTIME_ANCHOR + interval > 1000 ms |
| AC-AT-21 | `audit_order_events` table + index on `(order_id, event_seq_no)` | Direct SQL query | Events for a given orderId returned in `event_seq_no` ascending order |
| AC-AT-22 | `audit_order_events` table + index on `(instrument_id, execution_timestamp_ns)` | Direct SQL query | Session-layer events (`execution_timestamp_ns=0`) included via `receipt_timestamp_ns` |
| AC-AT-23 | `AuditEventConsumer` off-critical-path threading model | No blocking back-pressure toward matching thread | Audit consumer drops oldest events from in-memory queue before back-pressuring; matching thread never blocks |
| AC-AT-24 | `JdbcAuditEventLogWatermark`, `AuditRecoveryCoordinator` | `persistInTransaction()`, `runCatchUp()` | Watermark read on startup; resume from committed position |
| AC-AT-25 | `AuditEventConsumer` | `RECOVERY_FENCE` handling in `run()` | Orphan range events skipped; no duplicate records |
| AC-AT-26 | `InstrumentProcessor` iceberg refill path | Synthetic `NEW_ORDER` command with `receiptTimestampNs=clock.currentTimeNs()` | Refill produces `eventType=New` with same `orderId` |
| AC-AT-27 | `AuditRecoveryCoordinator` | Retention gap handling in `runCatchUp()` | ERROR logged; resume from earliest available; gap counter incremented |

---

## Concurrency Notes

- **Single clock instance:** `NanotimeAnchorClock` is constructed once in `market-app` and injected into both `FIXTranslator` (session thread) and `InstrumentProcessor` (matching thread). The volatile anchor pair allows lock-free reads from both threads simultaneously. The background refresh thread is the sole writer.
- **Timestamp ordering guarantee:** Because both session and matching threads call `currentTimeNs()` on the same `NanotimeAnchorClock`, the monotonic `System.nanoTime()` component ensures that `executionTimestampNs >= receiptTimestampNs` for any given order under normal conditions (barring anchor refresh discontinuities, which produce bounded drift rather than inversions in practice).
- **Rejection log:** In Topology A, the session thread calls `MpscArrayQueue.offer()` (the queue is multi-producer-safe if multiple session threads share one queue). In Topology B/C, each session process has its own Chronicle Queue appender to a shared shared-rejection Chronicle Queue file; Chronicle Queue appenders are single-writer-per-appender.
- **AuditEventConsumer is fully single-threaded:** It owns one JDBC connection, drains all sources in one loop, and commits one batch transaction at a time. No synchronization primitives are needed within the consumer.
- **cancelReasonCode assignment:** `InstrumentProcessor` is single-threaded per instrument. `cancelReasonCode` is set synchronously in the event emit path before the `MutableMatchingEvent` is written to the `EventLogWriter` or SPSC queue. No races are possible.
- **Off-critical-path guarantee:** The matching thread never waits for the audit consumer. In Topology A, the `SpscArrayQueue.offer()` returns false (drop) if full. In Topology B/C, the matching thread appends to Chronicle Queue without blocking; the audit consumer tailer is independent. The matching thread never holds a reference to any `AuditEventConsumer` state.
- **Per-process rejection sequence counter:** `AtomicLong rejectionSeqCounter` in `FIXTranslator` (or a shared instance in `MarketAcceptor`) provides monotonically increasing `event_seq_no` values for `shard_id=-1` audit records. In multi-process Topology B/C each session process has its own counter, but they write to a shared rejection Chronicle Queue whose Chronicle Queue `index` value provides the unique `event_seq_no` (the per-process counter is used in Topology A only).

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 009 — Persistence and Recovery | `EventLog` is the authoritative source for matching-layer audit events in Topology B/C. `RECOVERY_FENCE` mechanism (Rule P-19) bounds the orphan event range the audit consumer must skip on recovery. Event log retention bounds maximum restorable catch-up window. |
| Feature 015 — Audit Layer High Availability | Feature 028 extends and subsumes Feature 015. Watermark infrastructure, `ShardTailerState`, `AuditRecoveryCoordinator`, and `JdbcAuditEventLogWatermark` patterns are reused. Fill-only `market_trade_records` writes are replaced by all-event `audit_order_events` writes. |
| Feature 001 — CLOB Matching Engine | CLOB fills produce the `PartialFill` and `Fill` events and determine per-fill event granularity (one event per resting order consumed in a sweep). |
| Feature 002 — Order Lifecycle | All lifecycle state transitions (New, PartialFill, Fill, Cancelled, Expired, Rejected, Replace) are covered by the audit trail. |
| Feature 005 — FIX Session | Session layer is the source of `receiptTimestampNs` and the emitter of audit rejection notifications. |
| Feature 007 — Stop Order Trigger | Stop acceptance produces a New event; trigger conversion produces a second New event; both require audit records. `receiptTimestampNs` for the trigger conversion is set to `clock.currentTimeNs()` at the matching layer. |
| Feature 008 — Cancel-on-Disconnect | CoD cancellations produce `cancelReasonCode=COD` audit records. |
| Feature 020 — Kill Switch | Kill switch cancellations produce `cancelReasonCode=KILL_SWITCH` audit records. |
| Feature 022 — Trade Bust / Correction | TradeBust and TradeCorrect `ExecType` values (7 and 8) must be added to the `ExecType` enum and handled in `AuditOrderEventMapper`. The `bustCorrectionRef` and `operatorId` fields are populated from the `MatchingEvent` fields added by Feature 022. |
| Feature 023 — Iceberg Orders | Iceberg refill synthetic New commands produce `eventType=New` audit records with the same `orderId` as the original order. |
| Feature 027 — Rate Limiting | Rate-limit rejections are session-layer rejections (pre-trade check failures) and produce audit records via the rejection log path with `executionTimestampNs=0`. |