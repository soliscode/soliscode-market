# Feature Implementation Design: 022 — Trade Bust / Correction

> Source: docs/system-design/features/022-trade-bust-correction/
> Status: Design complete, implementation not started.

---

## Summary

Trade bust and correction are operator-only administrative operations that retroactively cancel or modify a previously executed fill. The feature spans five modules: `market-api` (new interface and enum values), `market-session` (fill record store implementations, execution report construction, GTD re-evaluation, risk accumulator adjustment, drop copy fan-out, audit enqueue), `market-matching` (fill index in `InstrumentProcessor`, order-state mutations, `AdminCommandProcessor` extension), `market-audit` (bust/correction audit records), and `market-admin` (REST endpoints, eligibility validation). Commands flow: admin → sequencer → matching → session → participants.

---

## 1. Decisions

| # | Decision | Choice | Rationale |
|---|----------|--------|-----------|
| D-1 | `FillRecordStore` location and topology split | Interface in `market-api`; `InMemoryFillRecordStore` and `JdbcFillRecordStore` implementations in `market-session`; `market-admin` receives a read-only view via the `market-api` interface injected by `market-app`. | Follows the `ExecIdGenerator`/`TradeReportIdGenerator` pattern. No new module. |
| D-2 | Fill index ownership in matching layer | Pre-allocated `LongHashMap<FillEntry>` fill index as a new field in `InstrumentProcessor`; pooled `FillEntry` objects (`buyOrderId`, `sellOrderId`, `fillPrice`, `fillQty`, `bustedFlag`) claimed on each fill, released on bust. ~56 bytes per entry, bounded by pool capacity. | Keeps fill state on the matching thread with no cross-thread access. Pool bounds memory; release on bust is safe because a busted fill is never looked up again. |
| D-3 | `BustCorrectionEvent` SBE wire format | Emit two separate `MatchingEvent` frames (one per affected order) with new `execType` values `BustCancel` (7) and `BustCorrect` (8), keeping `templateId=2`. Session layer processes each order's adjusted state independently. | Consistent with how paired fill events are already handled. No new SBE template needed; only two new `execType` values. |
| D-4 | GTD expiry re-evaluation after bust | Session layer checks GTD expiry from `OrderContext` after receiving a `BustCorrectionEvent` that returns an order to working state; if expired, synthesises a new `MatchingCommand(Cancel)` and emits `ExecType=Cancelled`. | Consistent with `GtdExpiryMonitor` pattern. No wall-clock reads or expiry state added to matching layer. |
| D-5 | `AdminCommand` SBE schema extension | Extend `AdminCommand` (templateId=7) with three fixed tail fields: `fillId` (int64), `correctedPrice` (int64), `correctedQty` (int64). Total fixed size grows from 28 to 52 bytes. All existing command types set these fields to zero. | Standard SBE tail-extension pattern. Backward-compatible: existing decoders that stop reading after byte 28 are unaffected. |
| D-6 | Failure notification for second concurrent bust of same fill | Structured log entry and Micrometer counter `market.admin.bust-correction.late-failure` only. No async notification channel. | Consistent with existing pattern for post-sequencing anomalies. Operator's synchronous response already carries the sequencer ack; the race outcome is surfaced via observability. |
| D-7 | `FillRecordStore` write trigger | Inline fill record write into `ExecutionReportBuilder`: after assigning `ExecID`, call `fillRecordStore.record(fillId, execId, fillPrice, fillQty, buyOrderId, sellOrderId, timestamp)`. `FillRecordStore` injected at construction. | Follows established side-effect pattern (same as `OrderToTradeMonitor.recordTrade()` and `LastTradePriceCache.updateClob()`). |

---

## 2. Affected Modules

| Module | Change Type | Summary |
|--------|-------------|---------|
| `market-api` | Add | `FillRecordStore` interface; `ExecType.BUST_CANCEL` (7) and `ExecType.BUST_CORRECT` (8) enum values |
| `market-transport` | Modify | `AdminCommand` SBE schema: three tail fields; SBE codegen regenerated |
| `market-matching` | Modify | `FillEntry` record, `FillEntryPool`, fill index in `InstrumentProcessor`, bust/correction handling in `AdminCommandProcessor`, new `execType` emission |
| `market-session` | Add/Modify | `InMemoryFillRecordStore`, `JdbcFillRecordStore`, `BustCorrectionCommandHandler`; `ExecutionReportBuilder` extended; `TradeCaptureReportBuilder` extended |
| `market-audit` | Modify | `AuditEventConsumer` extended to handle bust/correction events; `BustCorrectionAuditRecord` value type |
| `market-admin` | Modify | `BustCorrectionValidator`, REST endpoints in `AdminRestController`, routing in `AdminCommandRouter` |
| `market-app` | Modify | Wire `FillRecordStore` bean; inject into `ExecutionReportBuilder` and admin validation path |

---

## 3. SBE Wire Format Changes

### 3.1 AdminCommand Extension (templateId=7)

The `AdminCommand` fixed block grows from 28 bytes to 52 bytes by appending three int64 tail fields. All previously-defined fields occupy identical byte offsets; no existing decoder is broken.

| Offset | Size | Field | Type | Notes |
|--------|------|-------|------|-------|
| 0 | 1 | commandType | uint8 | unchanged |
| 1 | 1 | *(padding)* | — | unchanged |
| 2 | 2 | sessionId | uint16 | unchanged |
| 4 | 4 | instrumentId | int32 | unchanged |
| 8 | 4 | firmId | int32 | unchanged |
| 12 | 4 | accountId | int32 | unchanged |
| 16 | 4 | parameter | int32 | unchanged |
| 20 | 8 | correlationId | int64 | unchanged |
| **28** | 8 | fillId | int64 | **new** — fill to bust or correct; 0 for all other command types |
| **36** | 8 | correctedPrice | int64 | **new** — corrected fill price (× 10⁹); 0 for bust or if price unchanged |
| **44** | 8 | correctedQty | int64 | **new** — corrected fill quantity; 0 for bust or if quantity unchanged |
| **52** | | **Total** | | |

New `AdminCommandType` enum values:

| Wire value | Name | Route |
|-----------|------|-------|
| 30 | `BUST_TRADE` | Sequencer |
| 31 | `CORRECT_TRADE` | Sequencer |

### 3.2 MatchingEvent execType Extension (templateId=2)

Two new `execType` values are appended to the existing `MatchingEvent` (templateId=2). The wire frame layout is unchanged (52 bytes). The session layer switches on `execType` to route events; the new values add two new branches.

| SBE numeric | Symbolic name | FIX 4.4 ExecType wire value | Meaning |
|-------------|--------------|----------------------------|---------|
| 7 | `BustCancel` | `H` | Order state reversal produced by a trade bust |
| 8 | `BustCorrect` | `G` | Order state adjustment produced by a trade correction |

Updated `MatchingEvent.execType` full table (appended to `java-conventions.md` Appendix):

| Value | Name |
|-------|------|
| 0 | New |
| 1 | PartialFill |
| 2 | Fill |
| 3 | Cancelled |
| 4 | Rejected |
| 5 | Replace |
| 6 | Expired |
| **7** | **BustCancel** |
| **8** | **BustCorrect** |

The `MatchingEvent` fields carry the following semantics for bust/correction events:

| Field | Bust (execType=7) | Correction (execType=8) |
|-------|-------------------|------------------------|
| `orderId` | Affected order identity | Affected order identity |
| `fillPrice` | Original fill price | Corrected fill price |
| `fillQuantity` | Busted fill quantity | Corrected fill quantity |
| `leavesQuantity` | leavesQty after bust | leavesQty after correction |
| `cumulativeQuantity` | cumQty after bust | cumQty after correction |
| `fillId` | fill identity (carried via `eventSeqNo` field repurposed — see §3.3) | same |

### 3.3 fillId Transport in MatchingEvent

> **Superseded by T-0209 (2026-09-29).** `MatchingEvent` now carries `fillId` in its own field: SBE
> `MatchingEvent` (templateId=2) field 12 at offset 136 (`sinceVersion=3`, blockLength 144), the text
> codec key `fillId`, and a trailing `long` in each event-log entry (entries written before T-0209
> decode as 0). The implementation never repurposed `eventSeqNo`; the paragraph below is the
> original design.
>
> **Fill-id layout (T-0209).** `fillId = (commandSeqNo << 20) | n`, where `commandSeqNo` is the
> sequence number of the command that produced the fill and `n` counts that command's fills from 1
> (`FillIdAllocator`, one per `MatchingInstruments` registry). Ids are unique across instruments —
> each engine used to number its fills from 1, so fills of different instruments collided in
> `AdminCommandProcessor.fillIndex` after #202 — and stable across restarts, because replaying the
> command log regenerates them. The sign bit stays clear, so a correction's id
> (`fillId ^ Long.MIN_VALUE`) never collides with a fill. `TradeReportID (571)` and `ExecRefID (19)`
> carry these ids.

`MatchingEvent` has an existing `eventSeqNo` field (8 bytes, offset 44). Bust and correction events are not written to the event log (they are admin-path, not hot-path events in Topology A; in Topology B/C they are written to the event log like any other event). The matching layer sets `eventSeqNo` to the `fillId` on `BustCancel` and `BustCorrect` events so the session layer can look up the fill record without an additional field. The session layer reads `eventSeqNo` as `fillId` when `execType` is 7 or 8.

---

## 4. New Classes

### 4.1 `FillRecordStore` (market-api)

**Package:** `com.soliscode.market.api`
**Kind:** Interface
**Thread safety:** Implementations must be safe for concurrent reads from the admin thread and writes from the session thread.

```java
/**
 * Stores a record for each fill at the time it is executed, and provides
 * read access for admin-layer bust/correction eligibility validation.
 *
 * <p>Writes occur on the session thread immediately after ExecID assignment.
 * Reads occur on the admin REST/FIX thread during eligibility validation.
 * Implementations must be thread-safe for concurrent access from these two threads.</p>
 */
public interface FillRecordStore {

    /**
     * Records a fill at the moment it is dispatched to participants.
     *
     * @param fillId        unique fill identity (= TradeReportID)
     * @param execId        the ExecID assigned to the fill execution report
     * @param fillPrice     fill price fixed-point × 10⁹
     * @param fillQty       fill quantity
     * @param buyOrderId    order identity of the buy side
     * @param sellOrderId   order identity of the sell side
     * @param buyOrderQty   original order quantity of the buy order
     * @param sellOrderQty  original order quantity of the sell order
     * @param timestampNanos wall-clock nanosecond timestamp of the fill
     */
    void record(long fillId, String execId, long fillPrice, long fillQty,
                long buyOrderId, long sellOrderId,
                long buyOrderQty, long sellOrderQty,
                long timestampNanos);

    /**
     * Looks up a fill record by fillId.
     *
     * @return the record, or null if not found
     */
    FillRecord find(long fillId);

    /**
     * Marks a fill as busted. Called by the session layer after sending
     * ExecType=H execution reports.
     *
     * @param fillId the fill to mark
     */
    void markBusted(long fillId);

    /**
     * Marks a fill as replaced by a corrected fill.
     *
     * @param fillId           the original fill
     * @param replacementFillId the new fill produced by the correction
     */
    void markCorrected(long fillId, long replacementFillId);
}
```

**`FillRecord` nested value type:**

```java
public record FillRecord(
    long fillId,
    String execId,
    long fillPrice,
    long fillQty,
    long buyOrderId,
    long sellOrderId,
    long buyOrderQty,
    long sellOrderQty,
    long timestampNanos,
    boolean busted,
    long replacementFillId   // 0 if not corrected
) {}
```

---

### 4.2 `InMemoryFillRecordStore` (market-session)

**Package:** `com.soliscode.market.session`
**Thread safety:** `ConcurrentHashMap<Long, FillRecord>` keyed on `fillId`; all operations are lock-free on the read path. Used in Topology A where both session and admin layers share the same JVM process.

**Constructor:**
```java
public InMemoryFillRecordStore() // no dependencies
```

**Implementation notes:**
- `record()` performs a `ConcurrentHashMap.put()`.
- `find()` performs a `ConcurrentHashMap.get()`.
- `markBusted()` and `markCorrected()` use `ConcurrentHashMap.compute()` to update the record atomically.
- Size is bounded by the number of fills since process start (or since last restart). No eviction; fills are retained for the lifetime of the process. In production this store should be sized for the expected daily fill volume.

---

### 4.3 `JdbcFillRecordStore` (market-session)

**Package:** `com.soliscode.market.session`
**Thread safety:** Uses a JDBC `DataSource` (connection pool). `record()` executes an `INSERT` on the session thread. `find()`, `markBusted()`, `markCorrected()` execute on the admin thread. JDBC connection pool serializes concurrent access at the database level.

**Schema (Flyway migration `V_fills__create_market_fills.sql`):**

```sql
CREATE TABLE market_fills (
    fill_id            BIGINT       NOT NULL PRIMARY KEY,
    exec_id            VARCHAR(64)  NOT NULL,
    fill_price         BIGINT       NOT NULL,
    fill_qty           BIGINT       NOT NULL,
    buy_order_id       BIGINT       NOT NULL,
    sell_order_id      BIGINT       NOT NULL,
    buy_order_qty      BIGINT       NOT NULL,
    sell_order_qty     BIGINT       NOT NULL,
    timestamp_nanos    BIGINT       NOT NULL,
    busted             BOOLEAN      NOT NULL DEFAULT FALSE,
    replacement_fill_id BIGINT
);
```

**Constructor:**
```java
public JdbcFillRecordStore(DataSource dataSource)
```

**Implementation notes:**
- `record()` uses a pre-prepared `INSERT` statement. Runs on the session thread; must complete without blocking the session thread for more than a few milliseconds (connection pool timeout governs this).
- `find()` is a SELECT by primary key; used only on the admin thread.
- `markBusted()` issues `UPDATE market_fills SET busted = TRUE WHERE fill_id = ?`.
- `markCorrected()` issues `UPDATE market_fills SET replacement_fill_id = ? WHERE fill_id = ?`.

---

### 4.4 `FillEntry` (market-matching)

**Package:** `com.soliscode.market.matching`
**Kind:** Mutable POJO, pooled. ~56 bytes.

```java
public final class FillEntry {
    public long fillId;
    public long buyOrderId;
    public long sellOrderId;
    public long fillPrice;
    public long fillQty;
    public boolean busted;
    // pool linkage
    public FillEntry next;

    public void reset() {
        fillId = 0; buyOrderId = 0; sellOrderId = 0;
        fillPrice = 0; fillQty = 0; busted = false; next = null;
    }
}
```

---

### 4.5 `FillEntryPool` (market-matching)

**Package:** `com.soliscode.market.matching`
**Kind:** Fixed-size array-backed pool. Allocation-free after construction. Single-threaded (matching thread only).

```java
public final class FillEntryPool {
    private final FillEntry[] entries;
    private int top;

    public FillEntryPool(int capacity) { ... }

    /** Claims a FillEntry from the pool. Returns null if exhausted. */
    public FillEntry claim() { ... }

    /** Returns a FillEntry to the pool. */
    public void release(FillEntry entry) { ... }
}
```

Pool size is governed by `market.matching.fill-entry-pool-size` (default: same as `order-state-pool-size`). Pool exhaustion logs a WARN and increments a counter; the fill is recorded with a null entry (bust of that fill will fail at the matching layer, causing a late-failure log entry).

---

### 4.6 `BustCorrectionValidator` (market-admin)

**Package:** `com.soliscode.market.admin`
**Thread safety:** Stateless; called from the REST handler thread and the QFJ admin session thread. All state accessed via the injected `FillRecordStore` (thread-safe).

**Constructor:**
```java
public BustCorrectionValidator(
    FillRecordStore fillRecordStore,
    InstrumentRegistry instrumentRegistry,
    AdminProperties adminProperties
)
```

**Key method:**

```java
/**
 * Validates a bust or correction request before forwarding to the sequencer.
 *
 * @param fillId         the fill to bust or correct (= TradeReportID)
 * @param correctedPrice corrected price (fixed-point × 10⁹); 0 for bust or unchanged
 * @param correctedQty   corrected quantity; 0 for bust or unchanged
 * @param isBust         true for BUST_TRADE, false for CORRECT_TRADE
 * @return null if valid; AdminErrorBody describing the rejection otherwise
 */
public AdminErrorBody validate(long fillId, long correctedPrice, long correctedQty, boolean isBust)
```

**Validation sequence (mirrors Rule TB-13):**

1. Check `market.admin.bust-correction.enabled`; return `INVALID_STATE` if false.
2. `fillRecordStore.find(fillId)` — return `NOT_FOUND` if null.
3. Check `record.busted()` — return `INVALID_STATE("Fill already busted")` if true.
4. For `CORRECT_TRADE`: check `correctedQty > 0` — return `INVALID_PARAMS` if not.
5. For `CORRECT_TRADE`: check `correctedPrice > 0` — return `INVALID_PARAMS` if not.
6. For `CORRECT_TRADE`: check `correctedQty <= min(record.buyOrderQty(), record.sellOrderQty())` — return `INVALID_PARAMS` if exceeded.
7. For `CORRECT_TRADE`: resolve `instrumentId` from `buyOrderId` upper bits; check corrected price conforms to tick size — return `INVALID_PARAMS` if not.

---

### 4.7 `BustCorrectionCommandHandler` (market-session)

**Package:** `com.soliscode.market.session`
**Thread:** Session thread (invoked from `ExecutionReportBuilder` upon receiving `execType=7` or `execType=8`).

Handles all session-layer responsibilities after a `BustCorrectionEvent` arrives from the matching layer.

**Constructor:**
```java
public BustCorrectionCommandHandler(
    OrderContextStore orderContextStore,
    ExecIdGenerator execIdGenerator,
    FillRecordStore fillRecordStore,
    TradeCaptureReportBuilder tradeCaptureReportBuilder,
    DropCopyDispatcher dropCopyDispatcher,
    PositionStore positionStore,
    DailyVolumeStore dailyVolumeStore,
    GtdExpiryMonitor gtdExpiryMonitor,
    SessionDispatcher sessionDispatcher,
    InstrumentRegistry instrumentRegistry
)
```

**Key method:**

```java
/**
 * Processes a bust or correction event for one affected order.
 *
 * Called twice per bust/correction operation: once for the buy-side order,
 * once for the sell-side order. The fill record lookup (for ExecRefID) is
 * performed on the first call; the result is cached for the second call via
 * a transient field set before both invocations.
 *
 * @param event     the MatchingEvent with execType=7 (BustCancel) or 8 (BustCorrect)
 * @param isBuySide true when processing the buy-side order of this trade
 */
public void handle(MatchingEvent event, boolean isBuySide)
```

Processing steps (per order, in order):

1. Look up `OrderContext` via `orderContextStore.get(event.orderId())`.
2. Assign new `ExecID` via `execIdGenerator.next()`.
3. Look up `FillRecord` from `fillRecordStore.find(fillId)` (fillId = `event.eventSeqNo()`).
4. Construct FIX `ExecutionReport` with `ExecType=H` (bust) or `ExecType=G` (correction):
   - `ExecRefID` (tag 19) = `fillRecord.execId()`
   - `LastPx` (tag 31) = `event.fillPrice()` (original for bust, corrected for correction)
   - `LastQty` (tag 32) = `event.fillQuantity()`
   - `LeavesQty`, `CumQty` from the event
   - `AvgPx` recomputed from updated `cumNotional / cumQty`
5. Send `ExecutionReport` via `Session.sendToTarget()` (stored in QFJ FileStore if session disconnected).
6. Update `OrderContext`: `cumQty`, `leavesQty`, `ordStatus`, `cumNotional`.
7. Check GTD expiry (step 7a): if order returns to working state and `OrderContext.expiryEpochMs > 0` and `expiryEpochMs <= System.currentTimeMillis()`, synthesise a cancel (see §6.4).
8. Adjust `PositionStore` and `DailyVolumeStore` (bust: reverse fill contribution; correction: reverse then add corrected; clamp at zero with WARN).
9. On first of the two invocations: construct `TradeCaptureReport` with `TradeReportTransType=1` (bust) or `2` (correction), `OrigTradeReportID` = `fillRecord.fillId()` (as string), offer to `DropCopyDispatcher`.
10. On first of the two invocations: call `fillRecordStore.markBusted(fillId)` (bust) or `fillRecordStore.markCorrected(fillId, newFillId)` (correction).
11. Enqueue audit record to the audit async write buffer.

---

## 5. Modified Classes

### 5.1 `InstrumentProcessor` (market-matching)

**New fields:**
```java
private final LongHashMap<FillEntry> fillIndex;   // keyed on fillId
private final FillEntryPool fillEntryPool;
```

**`fillIndex`** is pre-allocated via `new LongHashMap<>()` (Agrona) at construction, keyed by `fillId`. Capacity sized to `market.matching.fill-entry-pool-size`.

**Fill entry lifecycle:**

On every fill (within the existing match loop):
```java
FillEntry entry = fillEntryPool.claim();
if (entry != null) {
    entry.fillId = fillId;
    entry.buyOrderId = buyOrderId;
    entry.sellOrderId = sellOrderId;
    entry.fillPrice = fillPrice;
    entry.fillQty = fillQty;
    entry.busted = false;
    fillIndex.put(fillId, entry);
}
```

On bust (within `AdminCommandProcessor.handleBust()`):
```java
FillEntry entry = fillIndex.remove(fillId);
if (entry != null) {
    fillEntryPool.release(entry);
}
```

**No changes to the matching hot path** beyond the `fillEntryPool.claim()` call (which is allocation-free and O(1)).

---

### 5.2 `AdminCommandProcessor` (market-matching)

**Extended to handle `BUST_TRADE` (30) and `CORRECT_TRADE` (31).**

**Bust logic (`handleBust`):**

```
1. fillEntry = fillIndex.get(fillId)
   if null: emit BustCorrectionEvent with result=FAIL (late-failure path)
   if entry.busted: emit BustCorrectionEvent with result=FAIL
2. For buyOrderId and sellOrderId:
   a. orderState = orderManager.get(orderId)
   b. orderState.cumQty -= fillEntry.fillQty
   c. orderState.leavesQty += fillEntry.fillQty
   d. Recompute OrdStatus:
      - if orderState.status == CANCELLED: remain CANCELLED, leavesQty stays 0, cumQty decremented only
      - if leavesQty == 0: FILLED
      - else: WORKING (partially filled or new)
   e. If order returns to WORKING and instrument is in an accepting trading state:
      re-insert into OrderBook at original price with new time priority (entryNanos = current nanos).
   f. If instrument in non-accepting state (HALTED, CLOSED, etc.):
      set a HELD_PENDING_RESUME flag in the BustCorrectionEvent for this order.
3. Mark entry.busted = true; remove from fillIndex; release to pool.
4. Emit two MatchingEvents (execType=7): one for buyOrderId, one for sellOrderId.
   Set eventSeqNo = fillId on both events.
```

**Correction logic (`handleCorrect`):**

```
1. Apply bust of original fill (steps 1–3 above, without releasing to pool yet).
2. Apply corrected fill:
   a. For each affected order: cumQty += correctedQty, leavesQty -= correctedQty.
   b. Recompute OrdStatus.
   c. If order re-enters WORKING: same re-entry logic as bust.
3. Create a new FillEntry for the corrected fill (new fillId = fillId + 1 by convention,
   or assigned by the admin process and carried in a future extension field; for now use
   the original fillId XOR 0x8000_0000_0000_0000L as a transient correction identifier
   within the matching layer; the session layer assigns the true new TradeReportID).
4. Emit two MatchingEvents (execType=8): one per order.
   fillPrice = correctedPrice, fillQuantity = correctedQty, eventSeqNo = original fillId.
```

**Late-failure path (second concurrent bust, D-6):**

If `fillEntry == null` or `entry.busted == true` when a bust or correction command arrives:
- Log structured WARN: `"bust-correction.late-failure fillId={} commandType={} seqNo={}"`.
- Increment Micrometer counter `market.admin.bust-correction.late-failure`.
- Do NOT emit any `MatchingEvent`; the session layer receives nothing and takes no action.

---

### 5.3 `ExecutionReportBuilder` (market-session)

**New constructor parameter:**
```java
public ExecutionReportBuilder(
    ...,                          // existing parameters unchanged
    FillRecordStore fillRecordStore
)
```

**Fill record write (D-7):**

Within the existing fill processing path (after `execIdGenerator.next()` is called and before `Session.sendToTarget()`):

```java
if (event.execType() == ExecType.PARTIAL_FILL.wireValue()
        || event.execType() == ExecType.FILL.wireValue()) {
    fillRecordStore.record(
        tradeReportId, execId, event.fillPrice(), event.fillQuantity(),
        buyOrderId, sellOrderId, buyOrderQty, sellOrderQty,
        System.nanoTime()
    );
}
```

**Bust/correction dispatch:**

The existing `switch` on `execType` gains two new cases:

```java
case 7 -> bustCorrectionCommandHandler.handle(event, isBuySide(event.orderId()));
case 8 -> bustCorrectionCommandHandler.handle(event, isBuySide(event.orderId()));
```

`isBuySide` is determined by looking up `OrderContext.side`. The two events for the same fill arrive sequentially on the same session thread (since both affected orders belong to sessions whose events flow through the same `InstrumentProcessor`'s outbound queue). The `BustCorrectionCommandHandler` uses a transient flag to know whether it is processing the first or second order of the pair.

---

### 5.4 `TradeCaptureReportBuilder` (market-session)

Extended with a new overload for bust/correction:

```java
/**
 * Builds a TradeCaptureReport for a bust or correction of a prior trade.
 *
 * @param fillRecord        the original fill record (source of OrigTradeReportID and counterparty ids)
 * @param buyCtx            OrderContext for the buy-side order
 * @param sellCtx           OrderContext for the sell-side order
 * @param lastPx            fill price for this report (original for bust, corrected for correction)
 * @param lastQty           fill quantity for this report
 * @param transactTimeNanos UTC nanosecond timestamp of the bust/correction
 * @param transType         1=Cancel (bust), 2=Replace (correction)
 */
quickfix.Message buildBustCorrection(
    FillRecord fillRecord,
    OrderContext buyCtx, OrderContext sellCtx,
    long lastPx, long lastQty,
    long transactTimeNanos, int transType
)
```

The generated report sets:
- `TradeReportTransType` (tag 487) = `transType`
- `OrigTradeReportID` (tag 572) = `String.valueOf(fillRecord.fillId())`
- `TradeReportID` (tag 571) = a new unique ID from `TradeReportIdGenerator` (*T-0606:* `TradeReportIdGenerator` and `DropCopyDispatcher` are gone; ADR 064 numbers reports by their fill record, and busts and corrections reach drop copy on a cluster with T-0537)
- `LastPx` (tag 31) = `PriceScale.format(lastPx)`: the price at full precision without trailing zeros (ADR 046)
- `LastQty` (tag 32) = `lastQty`
- `TransactTime` (tag 60) = UTC timestamp formatted per FIX 4.4

---

### 5.5 `AdminRestController` (market-admin)

Two new endpoints (appended to existing `/admin/**` mapping):

```java
/**
 * POST /admin/trades/{tradeReportId}/bust
 *
 * Busts a fill by its TradeReportID. Validates eligibility, then forwards
 * AdminCommand(BUST_TRADE) to the sequencer via AdminCommandRouter.
 *
 * @return 200 OK with sequenceNumber if sequencer ack received;
 *         409 INVALID_STATE if already busted;
 *         404 NOT_FOUND if fillId unknown;
 *         400 INVALID_PARAMS for constraint violations
 */
@PostMapping("/trades/{tradeReportId}/bust")
ResponseEntity<?> bustTrade(@PathVariable long tradeReportId);

/**
 * POST /admin/trades/{tradeReportId}/correct
 *
 * Corrects a fill's price and/or quantity.
 * Body: { "price": <long>, "qty": <long> } — both optional; omit to leave unchanged.
 *
 * @return 200 OK with sequenceNumber on success
 */
@PostMapping("/trades/{tradeReportId}/correct")
ResponseEntity<?> correctTrade(
    @PathVariable long tradeReportId,
    @RequestBody TradeCorrectRequest body
);
```

`TradeCorrectRequest` is a simple Jackson-annotated record:
```java
public record TradeCorrectRequest(
    @JsonProperty("price") Long price,   // nullable; null = unchanged
    @JsonProperty("qty")   Long qty      // nullable; null = unchanged
) {}
```

Both endpoints delegate to `BustCorrectionValidator.validate()` before routing.

---

### 5.6 `AdminCommandRouter` (market-admin)

The `route()` method's dispatch table is extended:

```java
case BUST_TRADE, CORRECT_TRADE -> sequencerTransport.send(command);
```

(Bust and correction commands are sequenced, following the same path as `HALT_INSTRUMENT` and `KILL_SWITCH_*` commands.)

---

### 5.7 `AuditEventConsumer` (market-audit)

Extended to detect and record bust/correction events from the event stream.

**New filter condition:**

```java
if (event.execType() == 7 || event.execType() == 8) {
    auditWriter.writeBustCorrectionRecord(buildBustCorrectionRecord(event));
}
```

**`BustCorrectionAuditRecord` (new value type in `market-audit`):**

```java
public record BustCorrectionAuditRecord(
    long fillId,
    long orderId,
    int  operationType,   // 1=BUST, 2=CORRECTION
    long correctedPrice,
    long correctedQty,
    long timestampNanos,
    long sequenceNumber
) {}
```

The operator identity is not carried in the `MatchingEvent` (matching layer does not know operator identity). The `AuditEventConsumer` writes what it can from the event stream; the full operator identity is recorded by `AdminCommandLogger` in `market-admin` (Rule TB-20) and is a separate, complementary audit record. The `market-audit` record provides the nanosecond-precision timestamp correlated to the sequencer position (Rule TB-11 items 1 and 2).

---

## 6. Data Flows

### 6.1 Normal Fill → Fill Record Written

```
FIX NewOrderSingle (port A)
  → SessionHandler.onMessage()
  → FIXTranslator.translate()
  → MatchingCommand(NewOrder) → Sequencer → Matching layer
  → InstrumentProcessor: ClobMatchingEngine.match()
      → fill occurs: InstrumentProcessor claims FillEntry, populates fillIndex
  → MatchingEvent(execType=1 or 2) emitted for each side
  → ExecutionReportBuilder.handle(event)
      → ExecIdGenerator.next() → execId assigned
      → fillRecordStore.record(fillId, execId, ...) [D-7]
      → FIX ExecutionReport(ExecType=F) sent to participant
      → TradeCaptureReportBuilder.build() → DropCopyDispatcher.dispatch() [async]
```

### 6.2 Bust Trade Operator Flow

```
Operator: POST /admin/trades/{id}/bust
  → AdminRestController.bustTrade()
  → BustCorrectionValidator.validate()         [feature-flag, existence, busted-already checks]
      → fillRecordStore.find(fillId)
      → if invalid: return AdminErrorBody; no further action
  → AdminCommandRouter.route(AdminCommand(BUST_TRADE, fillId))
  → sequencerTransport.send(command)
  → Sequencer: assign seqNo N, append to log
  → AdminResponse(OK, seqNo=N) returned to operator
  → Matching layer: MdSbeInstrumentRouter routes AdminCommand(BUST_TRADE) to AdminCommandProcessor
      → AdminCommandProcessor.handleBust(fillId)
          → fillIndex.get(fillId) [FillEntry with buyOrderId, sellOrderId, fillQty, fillPrice]
          → for buyOrder and sellOrder:
              → OrderState: cumQty -= fillQty, leavesQty += fillQty, recompute OrdStatus
              → if returning to WORKING and instrument ACCEPTING: re-insert into OrderBook
              → if returning to WORKING and instrument HALTED/CLOSED: set HELD flag in event
          → entry.busted = true; fillIndex.remove; fillEntryPool.release
          → emit MatchingEvent(execType=7, orderId=buyOrderId, fillPrice, fillQty, leavesQty, cumQty, eventSeqNo=fillId)
          → emit MatchingEvent(execType=7, orderId=sellOrderId, fillPrice, fillQty, leavesQty, cumQty, eventSeqNo=fillId)
  → Session layer: ExecutionReportBuilder receives each event (execType=7)
      → BustCorrectionCommandHandler.handle(event, isBuySide)
          → OrderContext lookup for orderId
          → ExecIdGenerator.next() → new ExecID
          → fillRecordStore.find(fillId) → FillRecord (contains original ExecID for ExecRefID)
          → FIX ExecutionReport(ExecType=H, ExecRefID=origExecId, OrdStatus=...) sent
          → OrderContext updated (cumQty, leavesQty, ordStatus, cumNotional)
          → GTD expiry check [→ §6.4 if expired]
          → PositionStore: longQty(buy) -= fillQty; shortQty(sell) -= fillQty [clamped at 0]
          → DailyVolumeStore: dailyCumQty -= fillQty; dailyCumNotional -= fillPrice*fillQty [both sides, clamped]
          → [first invocation only] TradeCaptureReport(TradeReportTransType=1, OrigTradeReportID) built and offered to DropCopyDispatcher
          → [first invocation only] fillRecordStore.markBusted(fillId)
          → AuditRecord enqueued to async write buffer
  → Drop copy: DropCopyConsumerThread drains MPSC queue, sends TradeCaptureReport to DC sessions (async)
  → Audit: AuditEventConsumer tails event log, writes BustCorrectionAuditRecord
```

### 6.3 Correction Trade Flow

```
Operator: POST /admin/trades/{id}/correct {"price": P, "qty": Q}
  → AdminRestController.correctTrade()
  → BustCorrectionValidator.validate(fillId, P, Q, isBust=false)
      → all eligibility checks (existence, not busted, qty > 0, price > 0, qty <= min orderQty, tick size)
      → if invalid: return AdminErrorBody
  → AdminCommandRouter.route(AdminCommand(CORRECT_TRADE, fillId, correctedPrice=P, correctedQty=Q))
  → Sequencer: assign seqNo N, append to log
  → AdminResponse(OK, seqNo=N) returned
  → Matching layer: AdminCommandProcessor.handleCorrect(fillId, P, Q)
      → Bust original fill (same steps as §6.2 matching section)
      → Apply corrected fill: cumQty += Q, leavesQty -= Q on each order; recompute OrdStatus
      → If order returns to WORKING: re-insert into OrderBook (or HELD if HALTED)
      → emit MatchingEvent(execType=8, fillPrice=P, fillQty=Q, ..., eventSeqNo=fillId) for each order
  → Session layer: BustCorrectionCommandHandler.handle(event, isBuySide)
      → Same structure as bust (§6.2 session section) but:
          → ExecType=G (BustCorrect) in ExecutionReport
          → LastPx = corrected price, LastQty = corrected qty
          → AvgPx recomputed from updated cumNotional (reversal of original + addition of corrected)
          → PositionStore: reverse original; apply corrected
          → DailyVolumeStore: reverse original; apply corrected
          → TradeCaptureReport(TradeReportTransType=2) with corrected LastPx/LastQty
          → fillRecordStore.markCorrected(fillId, newFillId)
          → A new fill record is written for the corrected fill via fillRecordStore.record(...)
            so that the corrected fill is itself eligible for future bust/correction
```

### 6.4 GTD-Expired Order After Bust

```
BustCorrectionCommandHandler.handle() detects order returns to WORKING state
  → Check OrderContext.expiryEpochMs > 0
  → Check System.currentTimeMillis() >= expiryEpochMs
  → If expired:
      → Build FIX ExecutionReport(ExecType=H, OrdStatus=New) and send [bust report first]
      → Build FIX ExecutionReport(ExecType=4 [Cancelled], OrdStatus=4, Text="GTD order expired") and send
      → Build MatchingCommand(Cancel, orderId=...) and send to matching layer via SessionDispatcher
        [the matching layer will remove the re-inserted order; if not yet inserted due to HALTED state,
         the HELD flag was already set and no book entry exists to remove]
      → Final OrdStatus seen by participant: Cancelled
```

---

## 7. Configuration

### New Config Keys

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.admin.bust-correction.enabled` | boolean | `true` | Master switch. When false, all bust/correction requests return `INVALID_STATE`. |
| `market.matching.fill-entry-pool-size` | integer | equal to `market.matching.order-state-pool-size` | Pre-allocated pool size for `FillEntry` objects in the matching layer. Must be ≥ the maximum number of simultaneous resting fills (typically bounded by order-state-pool-size). |
| `market.session.fill-record-store-type` | enum | `MEMORY` | `MEMORY` = `InMemoryFillRecordStore`; `JDBC` = `JdbcFillRecordStore`. JDBC is required in Topology B/C for the admin process to read fill records from a separate JVM. |

### `MarketProperties` addition

```java
public record Admin(
    boolean bustCorrectionEnabled,       // market.admin.bust-correction.enabled
    String  fillRecordStoreType          // market.session.fill-record-store-type
) {}
```

### `MarketConfigValidator` additions

| Constraint | Condition | Error |
|------------|-----------|-------|
| JDBC fill record store in multi-process topology | `topology != SINGLE_PROCESS && fillRecordStoreType == MEMORY` | `"market.session.fill-record-store-type must be JDBC in multi-process topology for bust/correction admin access"` |
| Fill entry pool size | `fill-entry-pool-size < 1` | `"market.matching.fill-entry-pool-size must be ≥ 1"` |

---

## 8. Error Handling

| Condition | Layer | Behavior |
|-----------|-------|----------|
| `market.admin.bust-correction.enabled=false` | Admin | Return `AdminResponse(INVALID_STATE, "Trade bust/correction disabled")`; no sequencer interaction |
| `fillId` not found in `FillRecordStore` | Admin | Return `AdminResponse(NOT_FOUND)`; no command forwarded |
| Fill already busted | Admin | Return `AdminResponse(INVALID_STATE, "Fill already busted")`; no command forwarded |
| `correctedQty == 0` | Admin | Return `AdminResponse(INVALID_PARAMS, "Corrected quantity must be > 0")` |
| `correctedPrice == 0` | Admin | Return `AdminResponse(INVALID_PARAMS, "Corrected price must be > 0")` |
| Corrected quantity exceeds original orderQty on either side | Admin | Return `AdminResponse(INVALID_PARAMS, "Corrected quantity exceeds original order quantity")` |
| Corrected price violates tick size | Admin | Return `AdminResponse(INVALID_PARAMS, "Price does not conform to tick size")` |
| Second concurrent bust of same fill reaches matching layer (race) | Matching | `fillEntry.busted == true`; log WARN `"bust-correction.late-failure"`; increment `market.admin.bust-correction.late-failure` counter; no event emitted (D-6) |
| `FillEntryPool` exhausted on fill | Matching | Log WARN; no entry in fillIndex; bust of that fill produces late-failure outcome at matching layer |
| Bust of fill on cancelled order | Matching / Session | `OrderState.status == CANCELLED`: cumQty decremented only; leavesQty unchanged; no re-entry; `OrdStatus=4` in ExecutionReport (Rule TB-4 item 3) |
| Bust returns order to WORKING; instrument HALTED or CLOSED | Matching / Session | `HELD_PENDING_RESUME` flag in event; session layer holds order; re-submits `MatchingCommand(NewOrder)` when instrument-resumed notification arrives |
| Bust returns GTD order to WORKING; expiry already passed | Session | Emit `ExecType=H` then `ExecType=4 (Cancelled)`; synthesise `MatchingCommand(Cancel)`; final `OrdStatus=4` (§6.4) |
| `PositionStore` adjustment would produce negative value | Session | Clamp to 0; log WARN (Rule TB-12) |
| `DailyVolumeStore` adjustment would produce negative value | Session | Clamp to 0; log WARN |
| Session disconnected at time of bust/correction | Session | `ExecutionReport` stored in QFJ FileStore; delivered via gap-fill on reconnect (Rule TB-17) |
| Drop copy session queue full during fan-out | Session | Report not enqueued to that session's queue; counter incremented; report stored in QFJ FileStore (consistent with Feature 017 queue-full handling) |
| Order-entry session (port A) attempts to initiate bust/correction | Session | Rejected with `BusinessMessageReject` (`BusinessRejectReason=3`); no admin processing (Rule TB-1) |
| Bust of RFQ trade fill | Admin/Matching/Session | Identical to CLOB fill bust; RFQ fills produce same fill record structure; no RFQ engine changes (Rule TB-3) |
| Order has `pendingReplace=true` at time of bust | Session | Bust applied; `pendingReplace` flag remains set; pending replace result resolves against restored order state when it arrives (Edge Case) |
| Bust of FOK/IOC fill returning order to working | Session | Immediate cancellation (FOK/IOC orders cannot rest); `ExecType=H` followed by `ExecType=4 (Cancelled)`. No re-entry to order book (Rule TB-4) |
| Bust of fill at same price level with other resting orders | Matching | Re-entered order loses time priority; placed at the back of the price level queue (new arrival semantics) |
| Concurrent bust and correction for same fill | Admin | First to reach matching layer succeeds; second sees `fillEntry.busted == true` and produces late-failure. `INVALID_STATE` returned to the second operator |
| Post-settlement bust | Admin | Operators must manage settlement implications externally; the system has no guard preventing post-settlement busts. The audit trail provides the forensic record |
| Busts/corrections do NOT produce `BookChanged` events | Matching | Market data subscribers are not notified of bust/correction order state changes. Book depth is not affected by bust re-entry because the re-entered order has a new sequence position (Rule TB-19) |
| Firm-level accumulator adjustment | Session | `FirmPositionStore` and `FirmDailyVolumeStore` adjusted in addition to session-scoped stores; all five accumulator types (PositionStore, DailyVolumeStore, FirmPositionStore, FirmDailyVolumeStore, OpenOrderTracker) are reversed/adjusted atomically within the same lock scope (Rule TB-12) |

---

## 9. Acceptance Criteria Mapping

| AC-ID | Criterion | Implementing Class(es) | Method(s) |
|-------|-----------|----------------------|-----------|
| AC-TB-01 | `POST /admin/trades/{id}/bust` returns OK; both sessions receive `ExecType=H` | `AdminRestController`, `BustCorrectionValidator`, `AdminCommandProcessor`, `BustCorrectionCommandHandler` | `bustTrade()`, `validate()`, `handleBust()`, `handle()` |
| AC-TB-02 | `ExecType=H` carries correct `ExecRefID`, `CumQty`, `LeavesQty`, `OrdStatus` | `BustCorrectionCommandHandler` | `handle()` step 4 |
| AC-TB-03 | Bust of only fill on `Filled` order → `OrdStatus=New`, `leavesQty = busted qty` | `AdminCommandProcessor`, `BustCorrectionCommandHandler` | `handleBust()`, `handle()` |
| AC-TB-04 | Bust of partial fill → `cumQty` decremented, `leavesQty` incremented | `AdminCommandProcessor`, `BustCorrectionCommandHandler` | `handleBust()` |
| AC-TB-05 | Bust of fill on cancelled order → `OrdStatus=Cancelled`; no re-entry | `AdminCommandProcessor` | `handleBust()` step 2d |
| AC-TB-06 | Bust of unknown `TradeReportID` → `NOT_FOUND`; no exec reports | `BustCorrectionValidator` | `validate()` step 2 |
| AC-TB-07 | Bust of already-busted fill → `INVALID_STATE`; no exec reports | `BustCorrectionValidator` | `validate()` step 3 |
| AC-TB-08 | Bust produces `TradeCaptureReport(TradeReportTransType=1, OrigTradeReportID)` on drop copy | `BustCorrectionCommandHandler`, `TradeCaptureReportBuilder` | `handle()` step 9 |
| AC-TB-09 | Bust updates `PositionStore`: `longQty(buy)` and `shortQty(sell)` decremented | `BustCorrectionCommandHandler` | `handle()` step 8 |
| AC-TB-10 | Bust updates `DailyVolumeStore` | `BustCorrectionCommandHandler` | `handle()` step 8 |
| AC-TB-11 | `POST /admin/trades/{id}/correct` returns OK; both sessions receive `ExecType=G` | `AdminRestController`, `AdminCommandProcessor`, `BustCorrectionCommandHandler` | `correctTrade()`, `handleCorrect()`, `handle()` |
| AC-TB-12 | `ExecType=G` carries `ExecRefID`, corrected `LastPx`, `LastQty`, adjusted `CumQty`, `LeavesQty`, recomputed `AvgPx` | `BustCorrectionCommandHandler` | `handle()` steps 4, 6 |
| AC-TB-13 | Correction reducing fill qty → `OrdStatus=Partially Filled` if `leavesQty > 0` | `AdminCommandProcessor`, `BustCorrectionCommandHandler` | `handleCorrect()` step 2b |
| AC-TB-14 | `correctedQty == 0` → `INVALID_PARAMS` | `BustCorrectionValidator` | `validate()` step 4 |
| AC-TB-15 | Corrected price not conforming to tick size → `INVALID_PARAMS` | `BustCorrectionValidator` | `validate()` step 7 |
| AC-TB-16 | Correction updates `PositionStore` and `DailyVolumeStore` (reverse + apply corrected) | `BustCorrectionCommandHandler` | `handle()` step 8 |
| AC-TB-17 | Order-entry session cannot initiate bust/correction | `SessionHandler` / `FIXTranslator` | Reject with `BusinessMessageReject` |
| AC-TB-18 | Audit record created for bust/correction with original fill identity and operator identity | `BustCorrectionCommandHandler`, `AdminCommandLogger`, `AuditEventConsumer` | steps 11, `route()` logging, audit tail |
| AC-TB-19 | Bust/correction reports carry a new unique `ExecID` | `BustCorrectionCommandHandler` | `handle()` step 2 |
| AC-TB-20 | Disconnected session receives `ExecType=H` via gap-fill on reconnect | QFJ `FileStore` + `Session.sendToTarget()` in `BustCorrectionCommandHandler` | step 5 |
| AC-TB-21 | Bust of GTD order with passed expiry → immediate cancellation, not re-entry | `BustCorrectionCommandHandler` | `handle()` step 7, §6.4 |
| AC-TB-22 | Bust of RFQ trade fill produces same `ExecType=H` reports and position adjustments | `FillRecordStore`, `AdminCommandProcessor`, `BustCorrectionCommandHandler` | same code paths; RFQ fills share fill record structure |
| AC-TB-23 | Second bust of same fill → `INVALID_STATE` | `BustCorrectionValidator` (first) or `AdminCommandProcessor` late-failure path (concurrent second) | `validate()` step 3; `handleBust()` late-failure |
| AC-TB-24 | Bust applied in FIFO order relative to concurrent order flow; no race | `SequencerProcessor` (assigns deterministic seqNo), `InstrumentProcessor` (single-threaded) | existing sequencer ordering guarantee |
| AC-TB-25 | Topology B/C: bust applied at same sequence position on standby | `SequencerLogReplayer`, `AdminCommandProcessor` | existing log-replay path |
| AC-TB-26 | Bust admin command logged with operator identity, fill identity, outcome | `AdminCommandLogger` | `route()` |
| AC-TB-27 | Correction produces `TradeCaptureReport(TradeReportTransType=2, OrigTradeReportID)` | `BustCorrectionCommandHandler`, `TradeCaptureReportBuilder` | `buildBustCorrection()` |
| AC-TB-28 | Bust restoring previously-breached position allows future orders up to restored headroom | `BustCorrectionCommandHandler` | `handle()` step 8 (PositionStore adjustment reduces accumulated exposure) |

---

## 10. Concurrency Notes

### Fill Index (market-matching)

`InstrumentProcessor.fillIndex` (`LongHashMap<FillEntry>`) is accessed exclusively on the matching thread that owns the instrument. No locking required. `FillEntryPool` is likewise single-threaded. These are off the hot matching path — `fillEntryPool.claim()` is called once per fill, not once per order scan.

### FillRecordStore Implementations

**`InMemoryFillRecordStore`**: Uses `ConcurrentHashMap<Long, FillRecord>`. Writes occur on the session thread (one writer per session, effectively sequential per session). Reads occur on the admin REST/QFJ thread. `ConcurrentHashMap` provides safe publication and consistent reads without explicit locks.

**`JdbcFillRecordStore`**: Uses a JDBC `DataSource` connection pool (HikariCP). The session thread acquires a connection, inserts, and releases. The admin thread acquires a different connection from the pool, queries, and releases. Database-level row locks handle concurrent updates to the same fill record (e.g., concurrent `markBusted` calls — the second is a no-op due to `UPDATE ... WHERE busted = FALSE`).

### BustCorrectionCommandHandler (market-session)

Invoked from the session thread (`ExecutionReportBuilder`'s event dispatch). The session thread is single-threaded per session. The two `MatchingEvent` frames for a single bust (one per affected order) arrive sequentially on the same outbound queue and are processed on the same session thread. A transient `pendingBustFillId` field in `BustCorrectionCommandHandler` tracks whether the handler is processing the first or second order of a pair (cleared after the second).

### AdminCommandRouter (market-admin)

The `route()` method may be called concurrently from the REST handler thread pool and the QFJ admin session thread. `AdminCommandRouter` is shared-read after construction (routing table is immutable). The underlying `AdminTransport.send()` implementations serialise concurrent access internally (`InProcessAdminTransport` delegates synchronously; `SocketAdminTransport` uses a `ReentrantLock` on the socket write/read pair).

### PositionStore and DailyVolumeStore (market-session)

These stores use the per-record locking already defined in Feature 018. `BustCorrectionCommandHandler` acquires the same locks as the fill update path to ensure consistent adjustment deltas.

---

## 11. Package and File Summary

### New files

| File | Module | Package |
|------|--------|---------|
| `FillRecordStore.java` | `market-api` | `com.soliscode.market.api` |
| `FillRecord.java` | `market-api` | `com.soliscode.market.api` |
| `InMemoryFillRecordStore.java` | `market-session` | `com.soliscode.market.session` |
| `JdbcFillRecordStore.java` | `market-session` | `com.soliscode.market.session` |
| `BustCorrectionCommandHandler.java` | `market-session` | `com.soliscode.market.session` |
| `FillEntry.java` | `market-matching` | `com.soliscode.market.matching` |
| `FillEntryPool.java` | `market-matching` | `com.soliscode.market.matching` |
| `BustCorrectionValidator.java` | `market-admin` | `com.soliscode.market.admin` |
| `BustCorrectionAuditRecord.java` | `market-audit` | `com.soliscode.market.audit` |
| `TradeCorrectRequest.java` | `market-admin` | `com.soliscode.market.admin` |

### Modified files

| File | Module | Changes |
|------|--------|---------|
| `ExecType.java` | `market-api` | Add `BUST_CANCEL(7)` and `BUST_CORRECT(8)` |
| `AdminCommandType.java` | `market-api` | Add `BUST_TRADE(30)` and `CORRECT_TRADE(31)`; update `isSequenced()` |
| `market-messages.xml` | `market-transport` | Extend `AdminCommand` (templateId=7) with three tail fields; SBE codegen re-run |
| `InstrumentProcessor.java` | `market-matching` | Add `fillIndex` and `fillEntryPool` fields; claim/release on fill |
| `AdminCommandProcessor.java` | `market-matching` | Add `handleBust()` and `handleCorrect()` methods |
| `ExecutionReportBuilder.java` | `market-session` | Inject `FillRecordStore`; call `fillRecordStore.record()` on fill; dispatch `execType=7/8` to `BustCorrectionCommandHandler` |
| `TradeCaptureReportBuilder.java` | `market-session` | Add `buildBustCorrection()` overload |
| `AdminRestController.java` | `market-admin` | Add `bustTrade()` and `correctTrade()` endpoints |
| `AdminCommandRouter.java` | `market-admin` | Route `BUST_TRADE` and `CORRECT_TRADE` to sequencer transport |
| `AuditEventConsumer.java` | `market-audit` | Handle `execType=7/8`; write `BustCorrectionAuditRecord` |
| `MarketProperties.java` | `market-app` | Add `bustCorrectionEnabled` and `fillRecordStoreType` to `Admin` record |
| `MarketConfigValidator.java` | `market-app` | Add fill-record-store-type and fill-entry-pool-size constraints |
| `TopologyAConfiguration.java` | `market-app` | Wire `InMemoryFillRecordStore` bean; inject into `ExecutionReportBuilder` and `BustCorrectionValidator` |
| `TopologyBCConfiguration.java` | `market-app` | Wire `JdbcFillRecordStore` bean; same injection targets |
| `java-conventions.md` | docs | Append `FillEntry`, `FillEntryPool`, `BustCorrectionCommandHandler`, `BustCorrectionValidator`, `InMemoryFillRecordStore`, `JdbcFillRecordStore`, `FillRecordStore` to class inventories; update SBE field values appendix |
| `api-contracts.md` | docs | Extend ExecType mapping table with `BustCancel` and `BustCorrect` |
