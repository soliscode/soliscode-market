# Feature Implementation Design: 026 — Incremental Market Data Feed

> Source: docs/system-design/features/026-incremental-market-data/
> Status: Design complete — implementation pending

---

## Summary

Feature 026 extends the market data broadcast layer (Feature 006) with a FIX 4.4 `MarketDataIncrementalRefresh (35=X)` feed. The matching layer is extended to emit `BookDelta` events (per-level ADD/MODIFY/DELETE) onto the same per-instrument off-critical-path queue that already carries `BookChanged` events, distinguished by a one-byte type prefix. The market-data layer is extended to apply delta entries in-place to `DepthCacheEntry`, encode a `35=X` body once per event using a new `DeltaEncoder`, and fan the pre-encoded bytes to incremental subscribers via the existing `IoThread` fan-out path with per-session FIX framing applied at write time. A new `BookDelta` interface in `market-api` and a `MutableBookDelta` POJO in `market-matching` mirror the established `BookChanged`/`MutableBookChanged` pattern. A dedicated `BookDeltaBufferPool` in `market-matching` provides per-instrument allocation-free delta buffers independent of the `BookChangedBufferPool`. Slow incremental subscribers degrade gracefully through a unified pending slot upgrade (DELTA to SNAPSHOT). The relay channel gains frame type `0x05` (DELTA); relay subscribers learn their mode at `MarketDataRequest` time via a `boolean incremental` flag stored in `SubscriberHandle`. Standby processes apply `BookDelta` events to `DepthCacheEntry` identically to the primary, keeping `DepthCacheEntry` current for promotion.

---

## 1. Decisions

| # | Decision | Choice | Rationale |
|---|----------|--------|-----------|
| D-1 | `BookDelta` accessor interface placement | Define a `BookDelta` accessor interface in `market-api` (mirroring `BookChanged`); `MutableBookDelta` POJO in `market-matching`; SBE flyweight in `market-transport` (if needed for Topology B/C multi-process path). `market-marketdata` reads via the interface. | Consistent with the existing `BookChanged`/`MutableBookChanged` pattern. Enforces compile-time layer isolation — `market-marketdata` depends only on `market-api`, never on `market-matching` or `market-transport` directly. |
| D-2 | `BookDelta` pool type | Dedicated `BookDeltaBufferPool` class in `market-matching`; independent per-instrument pool sized by `max-delta-entries`; `BookChangedBufferPool` unchanged. | Independent pool exhaustion detection per event type. `BookChanged` pool is never starved by delta events, and vice versa. Mirrors the proven `BookChangedBufferPool` design. |
| D-3 | Serialize-once `35=X` MDReqID substitution | Store the pre-encoded `35=X` body in two segments (`beforeMDReqId` and `afterMDReqId`); at write time the `IoThread` writes segment 1 + per-subscriber `MDReqID` bytes + segment 2 via three sequential `System.arraycopy` calls. | Allocation-free; no padding waste; handles variable-length `MDReqID` values correctly. Direct extension of the Feature 006 serialize-once invariant (Rule D-06) to the incremental path. |
| D-4 | `SubscriptionRegistry` flag storage | Add a `boolean incremental` field to the existing `SubscriberHandle` record. | Co-located with all other per-subscription state; zero additional lookup cost; minimal change to existing structure. |
| D-5 | `DepthCacheEntry` ADD entry sorted insertion | Binary search for the insertion point followed by `System.arraycopy` to shift existing entries. | Consistent with the `SortedLongKeyMap` binary-search-insert pattern used throughout the codebase. O(depth) insertion on small arrays (depth ≤ 10); no allocation. |
| D-6 | Relay subscriber flag storage | Store the `boolean incremental` flag in the relay's per-subscriber handle (mirroring primary's `SubscriberHandle.incremental`); iterate the full subscriber list per instrument per frame and check the flag. | O(subscribers per instrument) per frame; consistent with primary's model; no separate subscriber partition structure needed. |
| D-7 | `DeltaEncoder` class decomposition | Introduce a new `DeltaEncoder` class in `market-marketdata` solely responsible for encoding `35=X` bodies; owns a pre-allocated encode buffer; independent of `SnapshotEncoder`. | Separate class avoids aliasing risk when both snapshot and delta buffers are needed simultaneously (e.g. coalescing path encodes a `35=W` from `DepthCacheEntry` while a `35=X` body from a recent delta is still in an IoThread slot). Independently testable. |

---

## 2. Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-api` | New interface and enum | `BookDelta` accessor interface; `UpdateAction` enum |
| `market-transport` | New/modified | `MutableBookDelta` SBE flyweight (Topology B/C); `DELTA` frame type constant `0x05` in relay protocol |
| `market-matching` | New/modified classes | `MutableBookDelta` POJO; `BookDeltaBufferPool`; `InstrumentProcessor` — emit `BookDelta` vs `BookChanged` logic, `max-delta-entries` fallback |
| `market-marketdata` | New/modified classes | `DeltaEncoder`; `DepthCacheEntry` — ADD/MODIFY/DELETE patch methods; `SubscriberHandle` — `incremental` flag; `BookChangeConsumer` — dispatch on event type byte, delta path, coalescing slot upgrade; `MarketDataAcceptor` — `MDUpdateType` parsing; `RelayFrameDispatcher` (new) — DELTA frame type routing, per-subscriber flag |
| `market-app` | Modified | `MarketProperties` — new `Incremental` nested record; `TopologyAConfiguration` / `TopologyBCConfiguration` — wire `BookDeltaBufferPool` and `DeltaEncoder`; `MarketConfigValidator` — validate `max-delta-entries`, `delta-buffer-size`, enablement checks |

---

## 3. SBE Wire Format Changes

### 3.1 `BookDelta` Buffer Layout (custom binary, not SBE-flyweighted)

The `BookDelta` event uses the same pre-allocated `DirectBuffer` pooling model as `BookChanged`. The buffer is not SBE-flyweighted; it uses a custom layout read by `BookChangeConsumer` via the `BookDelta` interface. The buffer carries a one-byte type prefix of `0x06` (DELTA event type on the off-critical-path queue, distinct from the existing `0x02` BookChanged type).

| Field | Type | Size | Notes |
|-------|------|------|-------|
| Type byte | uint8 | 1 byte | `0x06` = BookDelta (distinguishes from BookChanged `0x02` on the shared queue) |
| Padding | — | 3 bytes | Alignment |
| Sequence number | int64 | 8 bytes | Per-instrument monotonic counter shared with `BookChanged`; encoded as FIX tag 83 (`RptSeq`) |
| Instrument identity | int32 | 4 bytes | Integer instrument ID |
| Entry count | uint8 | 1 byte | Number of level-change entries (1 to `max-delta-entries`) |
| Padding | — | 3 bytes | Alignment |
| Per-entry array (repeated `entryCount` times): | | | |
| — Side | uint8 | 1 byte | 0=Buy, 1=Sell |
| — Update action | uint8 | 1 byte | 0=ADD, 1=MODIFY, 2=DELETE |
| — Padding | — | 2 bytes | Alignment |
| — Price | int64 | 8 bytes | Fixed-point × 10,000 |
| — Quantity | int64 | 8 bytes | Aggregate quantity at this level after the operation; 0 on DELETE |
| — Order count | int32 | 4 bytes | `ORDER_COUNT` group only; absent (buffer not allocated for this field) when group disabled |
| — Padding | — | 4 bytes | `ORDER_COUNT` group only; alignment |
| **Per-entry size (ORDER_COUNT disabled)** | | **20 bytes** | |
| **Per-entry size (ORDER_COUNT enabled)** | | **28 bytes** | |

**Buffer size formula:**
- `ORDER_COUNT` disabled: `20 + max-delta-entries × 20` bytes
- `ORDER_COUNT` enabled: `20 + max-delta-entries × 28` bytes

The `delta-buffer-size` config key is computed from this formula at startup if not explicitly configured.

**SBE template ID assignment:** The `BookDelta` event uses SBE template ID `9` when encoded in multi-process topologies (Topology B/C). The existing assignments (1–8) are unchanged. For Topology A (in-process transport), `MutableBookDelta` is passed as an object reference — no encoding applied.

**Updated SBE template ID table:**

| Template ID | Message |
|-------------|---------|
| 1 | `MatchingCommand` |
| 2 | `MatchingEvent` |
| 3 | `PriceReference` |
| 4 | `BookChanged` |
| 5 | `RfqCommand` |
| 6 | `RfqEvent` |
| 7 | `AdminCommand` |
| 8 | `AdminResponse` |
| 9 | `BookDelta` (new) |

### 3.2 Relay Channel DELTA Frame (0x05)

The relay channel protocol is extended with frame type `0x05` (DELTA). The frame carries the pre-encoded `35=X` body (the two-segment `beforeMDReqId` + `afterMDReqId` bytes) produced by the primary's `DeltaEncoder`, along with the split-point offset needed for per-subscriber MDReqID substitution.

| Field | Type | Size | Notes |
|-------|------|------|-------|
| Frame type | uint8 | 1 byte | `0x05` = DELTA |
| Padding | — | 3 bytes | Alignment |
| Instrument identity | int32 | 4 bytes | |
| Body length | int32 | 4 bytes | Total byte count of `segment1 + segment2` (excluding MDReqID placeholder) |
| Segment 1 length | int32 | 4 bytes | Byte count of `beforeMDReqId` segment |
| Encoded body | byte[] | `bodyLength` bytes | `beforeMDReqId` bytes followed immediately by `afterMDReqId` bytes |

The relay reads `segment1Length` to locate the MDReqID insertion point. At write time, the relay IoThread writes: `segment1` (bytes 0..segment1Length-1) + per-subscriber MDReqID bytes + `segment2` (remaining bytes).

Existing frame types are unchanged: `0x01` (SNAPSHOT), `0x02` (DUMP_BEGIN), `0x03` (DUMP_ENTRY), `0x04` (DUMP_END).

---

## 4. New Classes

### 4.1 `BookDelta` Interface (`market-api`)

**Package:** `com.soliscode.market.api`
**Purpose:** Accessor interface over a pre-allocated buffer holding a per-level delta event. Mirrors `BookChanged`. Decouples `BookChangeConsumer` from the concrete buffer type.
**Thread safety:** Single-writer (matching thread); single-reader (market-data consumer thread). Ownership transferred via the shared SPSC queue.

```java
public interface BookDelta {
    long   sequenceNumber();
    int    instrumentId();
    int    entryCount();
    int    side(int entry);          // 0=Buy, 1=Sell
    long   price(int entry);         // fixed-point x10000
    long   quantity(int entry);      // aggregate qty after operation; 0 on DELETE
    int    updateAction(int entry);  // UpdateAction ordinal: 0=ADD, 1=MODIFY, 2=DELETE
    // ORDER_COUNT group only (returns 0 when group disabled)
    int    orderCount(int entry);
}
```

### 4.2 `UpdateAction` Enum (`market-api`)

**Package:** `com.soliscode.market.api`
**Purpose:** Typed enumeration of the three delta operations, mapped to FIX `MDUpdateAction` (tag 279) values.

```java
public enum UpdateAction {
    ADD,     // tag 279 value 0 (New)
    MODIFY,  // tag 279 value 1 (Change)
    DELETE;  // tag 279 value 2 (Delete)
}
```

FIX wire values: `ADD=0`, `MODIFY=1`, `DELETE=2`.

### 4.3 `MutableBookDelta` POJO (`market-matching`)

**Package:** `com.soliscode.market.matching`
**Purpose:** Mutable POJO implementing `BookDelta`; wraps a pre-allocated `DirectBuffer`; all field writes are direct buffer writes; all field reads are direct buffer reads. No allocation after construction. Used in Topology A (in-process object reference) and as the write target before Topology B/C SBE encoding.

```java
public final class MutableBookDelta implements BookDelta {
    private final org.agrona.concurrent.UnsafeBuffer buffer;

    public MutableBookDelta(int bufferSize) {
        this.buffer = new org.agrona.concurrent.UnsafeBuffer(
            org.agrona.BufferUtil.allocateDirectAligned(bufferSize, 8));
    }

    // write methods used by InstrumentProcessor (hot path)
    public void setSequenceNumber(long seq) { buffer.putLong(8, seq); }
    public void setInstrumentId(int id)     { buffer.putInt(16, id); }
    public void setEntryCount(int n)        { buffer.putByte(20, (byte) n); }
    public void setEntry(int i, int side, int action, long price, long qty, int orderCount) {
        // base offset for entry i = 24 + i * entryStride
    }

    // BookDelta interface reads
    @Override public long sequenceNumber()         { return buffer.getLong(8); }
    @Override public int  instrumentId()           { return buffer.getInt(16); }
    @Override public int  entryCount()             { return buffer.getByte(20) & 0xFF; }
    // ... per-entry field reads at computed offsets
}
```

### 4.4 `BookDeltaBufferPool` (`market-matching`)

**Package:** `com.soliscode.market.matching`
**Purpose:** Per-instrument pre-allocated pool of `MutableBookDelta` instances for the `BookDelta` ownership protocol. Two JCTools SPSC queues — one carrying filled buffers from the matching thread to the market-data consumer, one returning empty buffers from the market-data consumer back to the matching thread. Mirrors `BookChangedBufferPool` exactly.
**Thread safety:** Strictly SPSC per queue.

```java
public final class BookDeltaBufferPool {
    private final org.jctools.queues.SpscArrayQueue<MutableBookDelta> pool;       // return path
    private final org.jctools.queues.SpscArrayQueue<MutableBookDelta> deltaQueue; // forward path

    public BookDeltaBufferPool(int poolSize, int bufferSize) {
        this.pool       = new org.jctools.queues.SpscArrayQueue<>(poolSize);
        this.deltaQueue = new org.jctools.queues.SpscArrayQueue<>(poolSize);
        for (int i = 0; i < poolSize; i++) {
            pool.offer(new MutableBookDelta(bufferSize));
        }
    }

    /** Called by matching thread to claim a buffer. Returns null if pool exhausted. */
    public MutableBookDelta claim()  { return pool.poll(); }

    /** Called by matching thread after writing all level entries. */
    public boolean enqueue(MutableBookDelta delta) { return deltaQueue.offer(delta); }

    /** Called by market-data consumer to drain. */
    public MutableBookDelta poll()   { return deltaQueue.poll(); }

    /** Called by market-data consumer after encoding is complete. */
    public void release(MutableBookDelta delta) { pool.offer(delta); }
}
```

Pool size: `market.market-data.pool-size` (shared configuration default). Buffer size: computed from `max-delta-entries` and `ORDER_COUNT` field-group presence at startup.

### 4.5 `DeltaEncoder` (`market-marketdata`)

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Encodes the `MarketDataIncrementalRefresh (35=X)` body once per `BookDelta` event, producing two byte-array segments (`beforeMDReqId` and `afterMDReqId`) for per-session MDReqID substitution at write time. Owns a pre-allocated encode buffer. Independent of `SnapshotEncoder` (separate class to avoid aliasing when both are in use simultaneously). Activated only when `market.market-data.incremental.enabled=true`.
**Thread safety:** Accessed only by the single `BookChangeConsumer` thread (T6).

```java
public final class DeltaEncoder {

    private final byte[] encodeBuffer;  // pre-allocated; max 35=X body size
    private final boolean orderCountEnabled;

    // After each encode(), these hold valid byte ranges within encodeBuffer:
    private int seg1Offset;
    private int seg1Length;
    private int seg2Offset;
    private int seg2Length;

    public DeltaEncoder(int maxBodySize, boolean orderCountEnabled) {
        this.encodeBuffer     = new byte[maxBodySize];
        this.orderCountEnabled = orderCountEnabled;
    }

    /**
     * Encodes the 35=X body from a BookDelta event.
     *
     * <p>The MDReqID field (tag 262) is encoded as a two-segment split:
     * segment 1 ends just before "262=" and segment 2 begins after
     * the MDReqID value placeholder. The IoThread writes:
     * seg1 + perSubscriberMDReqIDBytes + seg2.</p>
     *
     * @param delta    the BookDelta event to encode
     * @param rptSeq   the RptSeq value (= delta.sequenceNumber())
     * @return the total encoded body length (seg1Length + seg2Length, excluding MDReqID)
     */
    public int encode(BookDelta delta, long rptSeq) { ... }

    public byte[] encodeBuffer()   { return encodeBuffer; }
    public int seg1Offset()        { return seg1Offset; }
    public int seg1Length()        { return seg1Length; }
    public int seg2Offset()        { return seg2Offset; }
    public int seg2Length()        { return seg2Length; }
}
```

**Two-segment MDReqID encoding strategy (Decision D-3):**

The `35=X` FIX body contains `MDReqID` (tag 262) which differs per subscriber. Rather than encoding the body N times (once per subscriber) or padding a fixed-width field, `DeltaEncoder` encodes the body in two segments:

1. `beforeMDReqId`: all fields before `262=` (e.g. `8=FIX.4.4\x0135=X\x0183=<rptSeq>\x01268=<n>\x01...`). Note: fields before `MDReqID` are encoded in FIX field order.
2. `afterMDReqId`: all fields after the MDReqID value up to and including the end of the `NoMDEntries` repeating group.

At write time, the `IoThread` for each incremental subscriber:
1. `System.arraycopy(encodeBuffer, seg1Offset, socketBuf, pos, seg1Length)` — writes segment 1.
2. Writes `"262="` tag + subscriber's MDReqID bytes + SOH delimiter.
3. `System.arraycopy(encodeBuffer, seg2Offset, socketBuf, pos, seg2Length)` — writes segment 2.

The pre-session FIX framing (`BeginString`, `BodyLength`, `MsgSeqNum`, `SenderCompID`, `TargetCompID`, `SendingTime`, `CheckSum`) is applied around this three-part body at write time, exactly as for snapshot fan-out.

---

## 5. Modified Classes

### 5.1 `InstrumentProcessor` (`market-matching`)

**New fields:**
```java
private final BookDeltaBufferPool bookDeltaBufferPool;  // new, per-instrument
private final int maxDeltaEntries;                       // from config
```

**Modified method — book-change event emission:**

After each book-changing operation, `InstrumentProcessor` decides whether to emit a `BookDelta` or fall back to `BookChanged`:

```
count = number of price levels affected by this operation

if (incrementalEnabled && count > 0 && count <= maxDeltaEntries) {
    MutableBookDelta delta = bookDeltaBufferPool.claim();
    if (delta == null) {
        // pool exhausted — drop event, increment market.data.book_changed.dropped counter
        // DepthCache not updated for this event
        return;
    }
    long seqNo = ++instrumentSeqNo;
    delta.setSequenceNumber(seqNo);
    delta.setInstrumentId(instrumentId);
    delta.setEntryCount(count);
    // write each level entry (side, action, price, qty, optionally orderCount)
    bookDeltaBufferPool.enqueue(delta);
    // also emit PriceReference if best bid/ask changed (unchanged from Feature 006)
} else {
    // fallback to BookChanged (count > maxDeltaEntries, or incremental disabled,
    // or count == 0 for halt/EOD full-snapshot events)
    // existing BookChangedBufferPool claim + enqueue (unchanged)
}
```

**max-delta-entries fallback trigger conditions:**
- `count > maxDeltaEntries` — too many levels affected (e.g. large auction uncross).
- Halt / EOD / book-clear events always emit `BookChanged` (these are full-snapshot events by design per Rule IMD-09).
- `market.market-data.incremental.enabled=false` — all events fall through to `BookChanged`.

**Shared sequence counter:** The same `instrumentSeqNo` field is incremented for both `BookDelta` and `BookChanged` events. The counter is never reset within a session.

### 5.2 `BookChangeConsumer` (`market-marketdata`)

**New fields:**
```java
private final DeltaEncoder deltaEncoder;             // null if incremental.enabled=false
private final boolean incrementalEnabled;
```

**Modified `processEvents()` drain loop:**

The existing `drainBookChangedEvents()` method is extended to drain from both the `BookChanged` and `BookDelta` queues. In Topology A, the two queues are polled in round-robin to maintain ordering. In Topology B/C, the single Chronicle Queue stream carries both event types distinguished by the one-byte type prefix.

```java
private int drainBookEvents() {
    int count = 0;
    // Poll the unified typed queue (one byte prefix distinguishes DELTA from SNAPSHOT)
    while (true) {
        Object event = bookEventSource.poll();
        if (event == null) break;
        if (event instanceof BookDelta delta) {
            handleBookDelta(delta);
        } else if (event instanceof BookChanged changed) {
            handleBookChanged(changed);   // existing path, unchanged
        }
        count++;
    }
    return count;
}

private void handleBookDelta(BookDelta delta) {
    int instrumentId = delta.instrumentId();
    DepthCacheEntry entry = depthCacheStore.get(instrumentId);

    // Step 1: patch DepthCacheEntry in place (Rule IMD-07)
    entry.applyDelta(delta);

    // Step 2: encode 35=X body once (serialize-once invariant)
    if (leaseHolder.isHeld() && incrementalEnabled) {
        deltaEncoder.encode(delta, delta.sequenceNumber());
        // Step 3: dispatch to incremental subscribers via IoDispatcher
        ioDispatcher.dispatchDelta(instrumentId,
            deltaEncoder.encodeBuffer(),
            deltaEncoder.seg1Offset(), deltaEncoder.seg1Length(),
            deltaEncoder.seg2Offset(), deltaEncoder.seg2Length());
    }

    // Step 4: release buffer back to pool (regardless of lease state)
    bookDeltaBufferPool.release((MutableBookDelta) delta);
}
```

**Snapshot dispatch when `BookChanged` arrives with incremental subscribers:**

When a `BookChanged` event arrives (full snapshot, either from `BookChangedBufferPool` or as a max-delta-entries fallback), `BookChangeConsumer` dispatches a `35=W` to all subscribers of that instrument — both snapshot subscribers (existing path) and incremental subscribers (acting as a re-sync). Incremental subscribers receive the `35=W` on the existing `SnapshotEncoder` path; they detect a gap on the next `35=X` (non-contiguous `RptSeq`) and re-subscribe.

### 5.3 `DepthCacheEntry` (`market-marketdata`)

**New method — in-place delta patching:**

```java
/**
 * Applies one BookDelta event to this entry in place.
 * Each level entry is applied independently in the order it appears in the delta.
 * O(depth) per entry — acceptable because depth <= 10 in practice.
 */
public void applyDelta(BookDelta delta) {
    for (int i = 0; i < delta.entryCount(); i++) {
        int side   = delta.side(i);
        long price = delta.price(i);
        long qty   = delta.quantity(i);
        int action = delta.updateAction(i);
        int ordCnt = orderCountEnabled ? delta.orderCount(i) : 0;
        switch (action) {
            case 0 -> applyAdd(side, price, qty, ordCnt);
            case 1 -> applyModify(side, price, qty, ordCnt);
            case 2 -> applyDelete(side, price);
        }
    }
}
```

**ADD — binary search + `System.arraycopy` shift (Decision D-5):**

```java
private void applyAdd(int side, long price, long qty, int ordCnt) {
    long[] prices = (side == 0) ? bidPrices : askPrices;
    long[] qtys   = (side == 0) ? bidQtys   : askQtys;
    int[]  ords   = (side == 0) ? bidOrderCounts : askOrderCounts;
    int    count  = (side == 0) ? bidCount  : askCount;

    // For bids: descending price order. For asks: ascending price order.
    // Binary search for insertion point.
    int lo = 0, hi = count;
    while (lo < hi) {
        int mid = (lo + hi) >>> 1;
        boolean before = (side == 0) ? (prices[mid] < price) : (prices[mid] > price);
        if (before) hi = mid;
        else lo = mid + 1;
    }
    int insertAt = lo;

    if (count < depth) {
        // Shift existing entries right to make room
        System.arraycopy(prices, insertAt, prices, insertAt + 1, count - insertAt);
        System.arraycopy(qtys,   insertAt, qtys,   insertAt + 1, count - insertAt);
        if (ords != null) System.arraycopy(ords, insertAt, ords, insertAt + 1, count - insertAt);
        prices[insertAt] = price;
        qtys[insertAt]   = qty;
        if (ords != null) ords[insertAt] = ordCnt;
        if (side == 0) bidCount++; else askCount++;
    }
    // If count == depth and insertAt == depth: level is beyond published depth — ignore.
    // If count == depth and insertAt < depth: the new level displaces the worst level.
    // (The worst level falls off the bottom of the depth window; it is invisible to subscribers.)
    else if (insertAt < depth) {
        System.arraycopy(prices, insertAt, prices, insertAt + 1, depth - insertAt - 1);
        System.arraycopy(qtys,   insertAt, qtys,   insertAt + 1, depth - insertAt - 1);
        if (ords != null) System.arraycopy(ords, insertAt, ords, insertAt + 1, depth - insertAt - 1);
        prices[insertAt] = price;
        qtys[insertAt]   = qty;
        if (ords != null) ords[insertAt] = ordCnt;
    }
}
```

**MODIFY:**

```java
private void applyModify(int side, long price, long qty, int ordCnt) {
    long[] prices = (side == 0) ? bidPrices : askPrices;
    long[] qtys   = (side == 0) ? bidQtys   : askQtys;
    int[]  ords   = (side == 0) ? bidOrderCounts : askOrderCounts;
    int    count  = (side == 0) ? bidCount  : askCount;
    for (int i = 0; i < count; i++) {
        if (prices[i] == price) {
            qtys[i] = qty;
            if (ords != null) ords[i] = ordCnt;
            return;
        }
    }
    // If price not found (level is below depth boundary), ignore silently.
}
```

**DELETE:**

```java
private void applyDelete(int side, long price) {
    long[] prices = (side == 0) ? bidPrices : askPrices;
    long[] qtys   = (side == 0) ? bidQtys   : askQtys;
    int[]  ords   = (side == 0) ? bidOrderCounts : askOrderCounts;
    int    count  = (side == 0) ? bidCount  : askCount;
    for (int i = 0; i < count; i++) {
        if (prices[i] == price) {
            int tail = count - i - 1;
            System.arraycopy(prices, i + 1, prices, i, tail);
            System.arraycopy(qtys,   i + 1, qtys,   i, tail);
            if (ords != null) System.arraycopy(ords, i + 1, ords, i, tail);
            if (side == 0) bidCount--; else askCount--;
            return;
        }
    }
}
```

### 5.4 `SubscriberHandle` (`market-marketdata`)

**Added field:**

```java
public record SubscriberHandle(
    int     subscriberIndex,
    int     ioThreadIndex,
    int     sessionId,
    String  mdReqId,          // existing: echoed from MarketDataRequest tag 262
    boolean incremental        // NEW: true when MDUpdateType=1 was requested (Decision D-4)
) {}
```

The `incremental` flag is immutable for the lifetime of the subscription. When a subscriber replaces a subscription (idempotent re-subscribe), the old `SubscriberHandle` is discarded and a new one is created with the updated flag value.

### 5.5 `IoDispatcher` and `IoThread` (`market-marketdata`)

**`IoDispatcher` — new `dispatchDelta` method:**

```java
/**
 * Dispatches a pre-encoded 35=X body (two-segment format) to all incremental
 * subscribers of the given instrument.
 *
 * <p>Snapshot subscribers (handle.incremental == false) are skipped.</p>
 */
public void dispatchDelta(int instrumentId,
                           byte[] encodeBuffer,
                           int seg1Offset, int seg1Length,
                           int seg2Offset, int seg2Length) {
    List<SubscriberHandle> subscribers = registry.subscribersFor(instrumentId);
    for (int i = 0; i < subscribers.size(); i++) {
        SubscriberHandle sub = subscribers.get(i);
        if (!sub.incremental()) continue;   // skip snapshot subscribers
        IoThread owningThread = ioThreads[sub.ioThreadIndex()];
        owningThread.setDeltaPending(sub, instrumentId,
            encodeBuffer, seg1Offset, seg1Length, seg2Offset, seg2Length);
    }
    for (IoThread thread : ioThreads) {
        thread.signal();
    }
}
```

**`IoThread.PendingSlot` — unified slot (DELTA or SNAPSHOT):**

The existing `PendingSlot` structure is extended to hold either a delta or a snapshot, distinguishing them by a `slotType` field:

```java
enum SlotType { NONE, DELTA, SNAPSHOT }

class PendingSlot {
    SlotType slotType = SlotType.NONE;
    // For SNAPSHOT: full encoded body (existing fields)
    byte[] snapshotBody;
    int    snapshotLength;
    // For DELTA: two-segment encoded body + subscriber MDReqID
    byte[] seg1;
    int    seg1Length;
    byte[] seg2;
    int    seg2Length;
    byte[] mdReqIdBytes;    // subscriber-specific; pre-computed at subscribe time
    // Shared
    boolean dirty = false;
    int     coalescedCount = 0;
}
```

**`IoThread.setDeltaPending` — coalescing degradation (Rule IMD-08):**

```java
public void setDeltaPending(SubscriberHandle sub, int instrumentId,
                             byte[] buffer, int s1Off, int s1Len, int s2Off, int s2Len) {
    PendingSlot slot = getOrCreateSlot(sub.subscriberIndex(), instrumentId);
    if (slot.slotType == SlotType.NONE || slot.slotType == SlotType.DELTA && !slot.dirty) {
        // Slot empty or clean — place delta
        copyDeltaIntoSlot(slot, buffer, s1Off, s1Len, s2Off, s2Len, sub.mdReqId());
        slot.slotType = SlotType.DELTA;
    } else if (slot.slotType == SlotType.DELTA) {
        // Slot holds unwritten delta — coalesce: replace with snapshot from DepthCacheEntry
        encodeSnapshotFromDepthCache(slot, instrumentId, sub);
        slot.slotType = SlotType.SNAPSHOT;
        slot.coalescedCount++;
        // increment market.data.subscriber.coalesced counter
    } else {
        // slot.slotType == SlotType.SNAPSHOT — already coalesced previously
        // Refresh snapshot in place with latest DepthCacheEntry and incoming seqNo
        refreshSnapshotInSlot(slot, instrumentId, sub);
        slot.coalescedCount++;
        // increment market.data.subscriber.coalesced counter
    }
    slot.dirty = true;
}
```

Note: `encodeSnapshotFromDepthCache` and `refreshSnapshotInSlot` access the `DepthCacheStore` from the `IoThread`. This requires `IoThread` to hold a reference to `DepthCacheStore` (injected at construction). The snapshot re-encode for coalescing is an exceptional path and is not on the hot path; allocation is acceptable here but the existing `SnapshotEncoder` encode buffer is reused.

**`IoThread` write path for DELTA slots:**

When writing a DELTA slot, the `IoThread` applies the three-part write:
```java
// 1. Apply per-session FIX framing header (BeginString, BodyLength, MsgSeqNum, ..., SendingTime)
// 2. System.arraycopy(slot.seg1, 0, socketBuf, pos, slot.seg1Length)
// 3. Write "262=" + slot.mdReqIdBytes + SOH
// 4. System.arraycopy(slot.seg2, 0, socketBuf, pos, slot.seg2Length)
// 5. Write CheckSum trailer
```

### 5.6 `MarketDataAcceptor` (`market-marketdata`)

**Modified `onMessage` for `MarketDataRequest (35=V)`:**

```java
// Parse MDUpdateType (tag 265): 0 or absent = snapshot, 1 = incremental
int mdUpdateType = msg.isSetField(265) ? msg.getInt(265) : 0;
boolean incremental = (mdUpdateType == 1);

if (incremental && !incrementalEnabled) {
    // Send MarketDataRequestReject (Y), MDReqRejReason=99,
    // Text="Incremental feed not enabled"
    return;
}

// For each symbol in NoRelatedSym:
//   1. Validate symbol → instrumentId (reject with MDReqRejReason=0 on unknown symbol)
//   2. Check subscription count limits (Rule IMD-11 / Rule D-20)
//   3. Register SubscriberHandle with incremental flag
//   4. If incremental: send immediate 35=W snapshot from DepthCacheEntry with current RptSeq
//      (Rule IMD-04 — baseline snapshot before any deltas)
//   5. If snapshot: send immediate 35=W (existing path, unchanged)
```

The initial snapshot sent to an incremental subscriber (step 4) is encoded via `SnapshotEncoder` and delivered via `SnapshotPublisher`. It includes `RptSeq` set to `depthCacheEntry.lastSequenceNumber()`. No delta is dispatched to this subscriber until the initial snapshot write completes (enforced by the single-threaded `BookChangeConsumer` model — subscription registration and initial snapshot delivery happen in the `MarketDataAcceptor` QFJ callback thread; subsequent delta dispatch happens on the `BookChangeConsumer` thread T6; the ordering is guaranteed because `SubscriberHandle` registration completes before the QFJ callback returns, and T6 only dispatches to handles already in the registry).

### 5.7 `RelayFrameDispatcher` (`market-marketdata`) — new class

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Receives frames from the relay channel in the relay process; routes DELTA frames to incremental subscribers and SNAPSHOT frames to snapshot subscribers; applies per-subscriber flag; maintains unified pending slot for coalescing. Activated only in relay role (`market.market-data.relay.role=relay`).

```java
public final class RelayFrameDispatcher {

    private final SubscriptionRegistry registry;
    private final DepthCacheStore depthCacheStore;  // relay's local copy
    private final IoDispatcher ioDispatcher;

    /**
     * Processes a single relay frame received from the primary.
     * Called from the relay's frame-receive loop (single thread).
     */
    public void onFrame(byte frameType, int instrumentId,
                        byte[] body, int offset, int length) {
        switch (frameType) {
            case 0x01 -> onSnapshotFrame(instrumentId, body, offset, length);
            case 0x05 -> onDeltaFrame(instrumentId, body, offset, length);
            case 0x02 -> { /* DUMP_BEGIN: reset relay DepthCache for dump */ }
            case 0x03 -> onDumpEntry(instrumentId, body, offset, length);
            case 0x04 -> onDumpEnd();
            default   -> { /* unknown frame type: log WARN, increment counter */ }
        }
    }

    private void onSnapshotFrame(int instrumentId, byte[] body, int offset, int length) {
        // Update relay's local DepthCacheEntry from the snapshot body (Rule AC-MD-48)
        depthCacheStore.get(instrumentId).updateFromSnapshotFrame(body, offset, length);

        // Check if this is an empty-depth (halt/EOD) snapshot
        boolean isEmptyDepth = isEmptyDepthSnapshot(body, offset, length);

        List<SubscriberHandle> subscribers = registry.subscribersFor(instrumentId);
        for (SubscriberHandle sub : subscribers) {
            // Forward to: snapshot subscribers always; incremental subscribers only if empty-depth
            if (!sub.incremental() || isEmptyDepth) {
                ioDispatcher.dispatchSnapshot(sub, instrumentId, body, offset, length);
            }
        }
    }

    private void onDeltaFrame(int instrumentId, byte[] body, int offset, int length) {
        List<SubscriberHandle> subscribers = registry.subscribersFor(instrumentId);
        for (SubscriberHandle sub : subscribers) {
            if (sub.incremental()) {
                ioDispatcher.dispatchDeltaToSubscriber(sub, instrumentId, body, offset, length);
            }
        }
    }
}
```

**Relay coalescing (Decision D-6):** The relay's `IoThread` applies the same DELTA-to-SNAPSHOT coalescing rule as the primary (Rule IMD-08): if a DELTA frame arrives for a subscriber with a pending unwritten DELTA in its slot, the slot is upgraded to a SNAPSHOT encoded from the relay's local `DepthCacheEntry`. The `market.data.subscriber.coalesced` counter is incremented. The relay `DepthCacheStore` is maintained by incoming SNAPSHOT and DUMP_ENTRY frames (unchanged from Feature 006).

---

## 6. Data Flows

### 6.1 Normal Book Change with Incremental Subscriber

```
InstrumentProcessor (matching thread)
  |
  |-- bookDeltaBufferPool.claim()
  |-- write level entries into MutableBookDelta (type=DELTA, seqNo=N)
  |-- bookDeltaBufferPool.enqueue(delta)
  |
  v
BookDelta off-critical-path queue (SpscArrayQueue / Chronicle Queue)
  |
  v
BookChangeConsumer (T6 thread)
  |-- read type byte == DELTA
  |-- entry.applyDelta(delta)          // patch DepthCacheEntry in place
  |-- deltaEncoder.encode(delta, N)    // encode 35=X body once (serialize-once)
  |-- ioDispatcher.dispatchDelta(...)  // fan-out to incremental subscribers only
  |-- bookDeltaBufferPool.release(delta)
  |
  v
IoDispatcher
  |-- iterate subscribers for instrumentId
  |-- for each subscriber where handle.incremental == true:
  |     IoThread.setDeltaPending(sub, instrumentId, seg1, seg2)
  |-- signal IoThreads
  |
  v
IoThread (per-subscriber partition)
  |-- for each incremental subscriber:
  |     apply per-session FIX framing
  |     System.arraycopy(seg1)
  |     write "262=" + mdReqIdBytes + SOH
  |     System.arraycopy(seg2)
  |     write CheckSum trailer
  |     send to socket
  |
  v
Subscriber receives 35=X (MDUpdateAction per level, RptSeq=N)

Snapshot subscriber receives NO message for this BookDelta event.
```

### 6.2 Slow Incremental Subscriber — Coalescing Degradation

```
BookDelta seqNo=N arrives, socket not writable:
  IoThread.setDeltaPending():
    slot empty → place DELTA (seg1+seg2) in slot. slotType=DELTA. dirty=true.

BookDelta seqNo=N+1 arrives, socket still not writable:
  IoThread.setDeltaPending():
    slot.slotType == DELTA and slot.dirty == true
    → encodeSnapshotFromDepthCache(slot, instrumentId, sub)
      (reads current DepthCacheEntry, encodes 35=W with RptSeq=N+1)
    → slot.slotType = SNAPSHOT
    → slot.coalescedCount++
    → increment market.data.subscriber.coalesced counter

BookDelta seqNo=N+2 arrives, socket still not writable:
  IoThread.setDeltaPending():
    slot.slotType == SNAPSHOT
    → refreshSnapshotInSlot(slot, instrumentId, sub)
      (re-encodes 35=W with current DepthCacheEntry and RptSeq=N+2)
    → slot.coalescedCount++
    → increment market.data.subscriber.coalesced counter

Socket drains:
  IoThread writes the 35=W snapshot from slot.
  Subscriber receives 35=W with RptSeq=N+2.
  Next 35=X received has RptSeq=N+3 (not N+3 expected as N+2+1=N+3 — gap if N+2 was snapshot).
  Actually: subscriber's last received was RptSeq=N+2 (the snapshot); next delta has RptSeq=N+3.
  If no deltas were skipped after the snapshot was encoded, the stream is contiguous.
  If additional deltas arrived while the snapshot was pending, RptSeq will not be N+2+1 — gap detected.
  Subscriber re-subscribes with MDUpdateType=1; server delivers fresh 35=W baseline.
```

### 6.3 Relay DELTA Frame Propagation

```
BookChangeConsumer (primary, T6)
  |-- deltaEncoder.encode(delta, seqNo=N)
  |-- relayPublisher.publishDelta(instrumentId, seg1, seg2, seg1Length, seg2Length)
  |
  v
RelayChannel (Chronicle Queue in Topology B, Aeron MDC in Topology C)
  |-- 17-byte header: [frameType=0x05][instrumentId][seq=N][bodyLength], then body bytes
  |
  v
RelayFrameDispatcher (relay process)
  |-- onDeltaFrame(instrumentId, body, offset, length)
  |-- iterate subscribers for instrumentId
  |-- forward only to handles where handle.incremental == true
  |-- ioDispatcher.dispatchDeltaToSubscriber(sub, ...)
  |
  v
Relay IoThread
  |-- apply per-session FIX framing
  |-- three-part write: seg1 + mdReqIdBytes + seg2
  |-- send to relay subscriber's socket

Relay snapshot subscriber receives NO message (handle.incremental == false).

Halt event (empty-depth SNAPSHOT frame, type 0x01 with zero depth levels):
  |-- RelayFrameDispatcher.onSnapshotFrame detects isEmptyDepth == true
  |-- forwards to ALL subscribers regardless of incremental flag (Rule IMD-12)
```

### 6.4 max-delta-entries Fallback

```
InstrumentProcessor detects that the book-changing operation affects
count = 45 levels, and maxDeltaEntries = 32.

count > maxDeltaEntries:
  |-- InstrumentProcessor falls back to BookChangedBufferPool.claim()
  |-- writes full depth snapshot into MutableBookChanged
  |-- BookChangedBufferPool.enqueue(changed)

BookChangeConsumer (T6):
  |-- reads type byte == SNAPSHOT (BookChanged)
  |-- entry.updateFromBookChanged(changed)      // full overwrite
  |-- snapshotEncoder.encode(instrumentId, entry)
  |-- ioDispatcher.dispatch(instrumentId, ...)  // dispatch 35=W to ALL subscribers
      (both snapshot subscribers AND incremental subscribers receive 35=W)
  |-- BookChangedBufferPool.release(changed)

Incremental subscriber receives 35=W with RptSeq=N.
Next delta (if any) will have RptSeq=N+1.
If N+1 is contiguous with the subscriber's last received N, no gap — subscriber
receives 35=W silently as a re-sync baseline without requiring re-subscription.
If the subscriber missed previous events (e.g. was slow), gap detection triggers re-subscription.
```

---

## 7. Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.market-data.incremental.enabled` | `true`, `false` | `false` | Enable the incremental market data feed. When `false`, all `MDUpdateType=1` subscriptions are rejected; `BookDelta` events emitted by the matching layer are discarded by `BookChangeConsumer`. |
| `market.market-data.incremental.max-delta-entries` | positive integer | `32` | Maximum number of level-change entries in a single `BookDelta`. If a book-changing operation affects more levels, `InstrumentProcessor` falls back to emitting a `BookChanged`. Bounds the size of a single `35=X` message and the pre-allocated delta buffer. |
| `market.market-data.incremental.delta-buffer-size` | positive integer (bytes) | computed | Pre-allocated per-buffer size for `MutableBookDelta` instances in `BookDeltaBufferPool`. Computed at startup as `20 + max-delta-entries × (ORDER_COUNT disabled ? 20 : 28)` bytes. Operator-specified value overrides computed default; `MarketConfigValidator` warns if the specified value is less than the computed minimum. |
| `market.market-data.incremental.relay.delta-queue-capacity` | positive integer | `64` | Capacity of the relay channel's delta frame queue per relay process. Must be a power of 2 (JCTools requirement). |

**Delta buffer pool sizing:** The `BookDeltaBufferPool` uses `market.market-data.pool-size` (the same configuration key as `BookChangedBufferPool`) for the pool size (number of buffers per instrument). This is intentional: both pools serve bursts of the same magnitude for the same instruments. Operators may increase `pool-size` if both pools are observed to exhaust simultaneously.

---

## 8. Error Handling

| Condition | Behavior | Class responsible |
|-----------|----------|-------------------|
| `BookDelta` pool exhausted (`BookDeltaBufferPool.claim()` returns null) | Drop the delta event; increment `market.data.book_changed.dropped` counter (shared counter per Feature 006 semantics). `DepthCacheEntry` is not updated for the dropped event. The next successfully delivered event returns `DepthCacheEntry` to an accurate state. The matching layer does not fall back to `BookChanged` on pool exhaustion — dropping is consistent with Feature 006 Rule D-04. | `InstrumentProcessor` |
| `BookChanged` pool exhausted (existing behavior, unchanged) | Drop the snapshot event; increment `market.data.book_changed.dropped` counter. Unaffected by the addition of `BookDeltaBufferPool`. | `InstrumentProcessor` |
| `RptSeq` gap detected by subscriber | Subscriber sends a new `MarketDataRequest (35=V)` with `SubscriptionRequestType=1` and `MDUpdateType=1`. Server cancels the existing subscription entry and immediately delivers a fresh initial snapshot from `DepthCacheEntry`, followed by subsequent deltas. No replay of missed deltas. The server takes no action in response to a gap — gap detection is exclusively the subscriber's responsibility. | Subscriber-side; `MarketDataAcceptor` handles re-subscribe request |
| `max-delta-entries` exceeded for a single operation | `InstrumentProcessor` emits `BookChanged` instead of `BookDelta`. `BookChangeConsumer` dispatches `35=W` to all subscribers including incremental subscribers. Incremental subscriber may detect a gap if `RptSeq` is not contiguous and re-subscribes. | `InstrumentProcessor`, `BookChangeConsumer` |
| Relay DELTA frame lost (relay process failure) | Relay subscribers receive TCP disconnect and must reconnect. On reconnect, the relay serves a fresh initial snapshot from its local `DepthCacheEntry` after the subscriber re-subscribes. Consistent with Feature 006 relay failure handling (AC-MD-20). | `RelayFrameDispatcher`, `MarketDataAcceptor` |
| Slow incremental subscriber (socket not writable on delta arrival) | First coalesce: pending DELTA slot replaced with `35=W` from `DepthCacheEntry`; `market.data.subscriber.coalesced` incremented. Subsequent coalesces: snapshot refreshed in place. On drain: subscriber receives `35=W`, detects gap on next `35=X`, re-subscribes. Does not delay other subscribers. | `IoThread` |
| Relay-level slow incremental subscriber | Relay `IoThread` applies the same DELTA-to-SNAPSHOT coalesce rule. Relay encodes snapshot from relay's local `DepthCacheEntry`. `market.data.subscriber.coalesced` incremented. | Relay `IoThread` |
| `market.market-data.incremental.enabled=false` with `MDUpdateType=1` request | `MarketDataRequestReject (35=Y)`, `MDReqRejReason=99`, `Text="Incremental feed not enabled"`. | `MarketDataAcceptor` |
| `MDUpdateType=1` subscription exceeds `max-subscriptions-per-session` | `MarketDataRequestReject (35=Y)`, `MDReqRejReason=99`, `Text="Subscription limit exceeded"`. Existing subscriptions unaffected. | `MarketDataAcceptor` |
| `MDUpdateType=1` for unknown symbol | `MarketDataRequestReject (35=Y)`, `MDReqRejReason=0` (Unknown Symbol). Symbol validation occurs before subscription mode is evaluated. | `MarketDataAcceptor` |
| Halt/EOD event received by incremental subscriber | `InstrumentProcessor` emits `BookChanged` (full snapshot) for halt (non-empty) or empty-depth EOD. `BookChangeConsumer` dispatches `35=W` to all subscribers. Relay forwards halt `SNAPSHOT` frame to all relay subscribers regardless of incremental flag (Rule IMD-12). | `InstrumentProcessor`, `BookChangeConsumer`, `RelayFrameDispatcher` |
| Sequence number rollover | Subscriber observes an apparent gap (large `RptSeq` → small `RptSeq`) and re-subscribes. Server treats rollover as normal. Fresh initial snapshot carries the new sequence number as baseline. | Subscriber-side; standard re-subscribe flow |
| Session disconnect | All subscription entries (snapshot and incremental) for the session are removed by `SubscriptionRegistry.removeSession()`. No further delivery attempted. Consistent with Feature 006 AC-MD-07. | `MarketDataAcceptor.onLogout()`, `SubscriptionRegistry` |

---

## 9. Acceptance Criteria Mapping

| AC ID | Criterion summary | Implementing class and method |
|-------|-------------------|-------------------------------|
| AC-IMD-01 | `MDUpdateType=1` accepted; immediate `35=W` from `DepthCacheEntry` with current `RptSeq` | `MarketDataAcceptor.onMessage()` → `SnapshotPublisher.publishSnapshot()` |
| AC-IMD-02 | After initial snapshot, book change produces `35=X` with `RptSeq` = snapshot `RptSeq` + 1 | `InstrumentProcessor.emitBookDelta()` → `BookChangeConsumer.handleBookDelta()` → `DeltaEncoder.encode()` → `IoDispatcher.dispatchDelta()` |
| AC-IMD-03 | ADD action produces `35=X` with `MDUpdateAction=0`, correct side/price/qty | `InstrumentProcessor` — ADD entry in delta buffer; `DeltaEncoder.encode()` — writes tag 279 value 0 |
| AC-IMD-04 | MODIFY action produces `35=X` with `MDUpdateAction=1` | Same path, tag 279 value 1 |
| AC-IMD-05 | DELETE action produces `35=X` with `MDUpdateAction=2` and `MDEntrySize=0` | Same path, tag 279 value 2; qty = 0 in delta entry |
| AC-IMD-06 | Multiple level changes in one operation produce one `NoMDEntries` entry per level in the `35=X` | `InstrumentProcessor.emitBookDelta()` — writes all affected levels into single `MutableBookDelta`; `DeltaEncoder.encode()` — writes one repeating group entry per level |
| AC-IMD-07 | Snapshot subscriber (`MDUpdateType=0`) receives only `35=W`; coexists with incremental subscriber | `IoDispatcher.dispatchDelta()` — skips handles where `incremental == false`; `IoDispatcher.dispatch()` — skips handles where `incremental == true` (existing snapshot path unchanged) |
| AC-IMD-08 | Session holds snapshot subscription for instrument A and incremental for B simultaneously | `SubscriptionRegistry` — independent per `(sessionId, instrumentId)` pair; `SubscriberHandle.incremental` distinguishes mode |
| AC-IMD-09 | Subscriber detects gap, re-subscribes, receives fresh `35=W` then resumes `35=X` | `MarketDataAcceptor.onMessage()` — handles re-subscribe; `SnapshotPublisher` — delivers fresh baseline; gap detection is subscriber-side |
| AC-IMD-10 | No replay of missed deltas; gap recovery always via full snapshot | Design constraint: server is stateless; `BookChangeConsumer` never replays past delta events |
| AC-IMD-11 | `DepthCacheEntry` updated from `BookDelta`; re-subscriber receives current state | `BookChangeConsumer.handleBookDelta()` → `DepthCacheEntry.applyDelta()` before fan-out; `SnapshotPublisher` reads from `DepthCacheStore` |
| AC-IMD-12 | First coalesce: pending `35=X` replaced with `35=W`; `coalesced` counter incremented | `IoThread.setDeltaPending()` — DELTA slot upgrade to SNAPSHOT; Agrona counter increment |
| AC-IMD-13 | Second coalesce: snapshot refreshed in place; counter incremented again | `IoThread.setDeltaPending()` — SNAPSHOT slot in-place refresh |
| AC-IMD-14 | Slow subscriber does not delay other subscribers | I/O thread partition isolation (existing Feature 006 design, unchanged) |
| AC-IMD-15 | After socket drains following coalesce, subscriber receives `35=W`; subsequent `35=X` has non-contiguous `RptSeq`; re-subscribe succeeds | `IoThread` writes SNAPSHOT slot on drain; gap detection subscriber-side; `MarketDataAcceptor` handles re-subscribe |
| AC-IMD-16 | HALTED transition: all subscribers receive `35=W` with current book state; incremental `RptSeq` advances by 1 | `InstrumentProcessor` emits `BookChanged` for halt; `BookChangeConsumer.handleBookChanged()` dispatches `35=W` to all subscribers; shared sequence counter increments |
| AC-IMD-17 | EOD cancellation: all subscribers receive `35=W` with zero depth levels | `InstrumentProcessor` emits `BookChanged` with empty depth; same dispatch path |
| AC-IMD-18 | Auction uncross: `BookDelta` events emitted after uncross; MODIFY/DELETE per affected level | `AuctionManager` — post-uncross delta emission in `InstrumentProcessor`; one `BookDelta` per affected level set |
| AC-IMD-19 | PRE_OPEN: limit order produces `BookDelta` with ADD; incremental subscriber receives `35=X` | `InstrumentProcessor` — ADD entry emitted during collection phase; normal delta path |
| AC-IMD-20 | Subscription exceeding limit with `MDUpdateType=1` → `Y` reject, reason 99 | `MarketDataAcceptor.onMessage()` — subscription count check before mode-specific handling |
| AC-IMD-21 | `MDUpdateType=1` for unknown symbol → `Y` reject, reason 0 | `MarketDataAcceptor.onMessage()` — symbol validation before subscription mode evaluation |
| AC-IMD-22 | `incremental.enabled=false` with `MDUpdateType=1` → `Y` reject, reason 99, text "Incremental feed not enabled" | `MarketDataAcceptor.onMessage()` — feature flag check early in handler |
| AC-IMD-23 | Primary emits `DELTA (0x05)` frames on relay channel for `BookDelta` events | `BookChangeConsumer.handleBookDelta()` → `RelayPublisher.publishDelta()` |
| AC-IMD-24 | Relay forwards DELTA frames only to incremental subscribers | `RelayFrameDispatcher.onDeltaFrame()` — filter on `handle.incremental == true` |
| AC-IMD-25 | Relay coalescing: pending DELTA slot replaced with SNAPSHOT from relay `DepthCacheEntry`; counter incremented | Relay `IoThread.setDeltaPending()` — same DELTA-to-SNAPSHOT coalesce logic as primary |
| AC-IMD-26 | Halt event (empty-depth SNAPSHOT frame) forwarded to all relay subscribers regardless of flag | `RelayFrameDispatcher.onSnapshotFrame()` — `isEmptyDepth` check bypasses flag filter |
| AC-IMD-27 | HA failover (unplanned): incremental subscriber reconnects, re-subscribes, receives fresh snapshot then deltas | `MarketDataAcceptor` on new primary; standby's `DepthCacheEntry` kept current by `applyDelta()` calls; initial snapshot delivered from current `DepthCacheEntry` |
| AC-IMD-28 | HA planned handoff: behavior identical to AC-IMD-27 | Same path; `MarketDataHandoffGate` (unchanged from Feature 013) |
| AC-IMD-29 | `ORDER_COUNT` enabled: `35=X` entries include `NumberOfOrders` (tag 346); disabled: field absent | `DeltaEncoder.encode()` — conditional tag 346 write based on `orderCountEnabled` flag |
| AC-IMD-30 | `BookDelta` sequence number is the same per-instrument counter as `BookChanged`; monotonically increasing across both types; no gaps | `InstrumentProcessor` — single `instrumentSeqNo` field incremented for both `BookDelta` and `BookChanged` |
| AC-IMD-31 | Session disconnect removes all subscription entries; no further delivery | `MarketDataAcceptor.onLogout()` → `SubscriptionRegistry.removeSession()` |
| AC-IMD-32 | Resume from HALTED: first book change produces `BookDelta`; incremental subscriber receives `35=X` with `RptSeq` one greater than halt event's sequence number | `InstrumentProcessor` — resumes normal delta emission after HALTED state exits; shared counter is contiguous |
| AC-IMD-33 | Session replaces incremental with snapshot subscription: existing incremental subscription cancelled; receives `35=W` snapshots only | `MarketDataAcceptor.onMessage()` — idempotent replace logic; new `SubscriberHandle` created with `incremental=false` |
| AC-IMD-34 | Relay subscriber connects before `DUMP_END`: `MDUpdateType=1` request queued; initial snapshot and delta stream delivered after relay `DepthCacheEntry` populated | `RelayFrameDispatcher.onDumpEnd()` — flushes pre-ready request queue; `MarketDataAcceptor` sends initial snapshots; existing Feature 006 pre-ready queue mechanism extended to include incremental mode flag |

---

## 10. Concurrency Notes

| Thread | Data owned | Notes |
|--------|-----------|-------|
| Matching thread (`InstrumentProcessor`) | `BookDeltaBufferPool` (claim side); `MutableBookDelta` write | Sole producer of the delta queue. Sole consumer of the pool-return queue. No synchronisation required — strictly SPSC. `instrumentSeqNo` is owned exclusively by this thread. |
| Market-data consumer thread T6 (`BookChangeConsumer`) | `DepthCacheEntry` (patch path); `DeltaEncoder`; delta queue (consumer side); pool-return queue (producer side) | Single-threaded per instrument partition. `DepthCacheEntry.applyDelta()` is not thread-safe and must only be called from T6. `DeltaEncoder.encode()` is not thread-safe; called only from T6. |
| IoThread (per partition) | `PendingSlot` structures for its subscriber partition; `DepthCacheStore` (read-only for coalesce re-encode) | Each `IoThread` owns a disjoint subscriber partition. No contention between IoThreads. `setDeltaPending()` is called by `IoDispatcher` from T6 (the BookChangeConsumer thread) — if the IoThread and BookChangeConsumer are on different threads, `PendingSlot` writes require volatile or synchronised access. The existing Feature 006 design uses a signal/wait model; the same mechanism covers delta slots. |
| Relay frame-receive thread | `RelayFrameDispatcher`; relay `DepthCacheEntry` | Single-threaded per relay process. Frame dispatch and `DepthCacheEntry` updates are all on this thread. |
| QFJ session thread | `MarketDataAcceptor` (subscribe/unsubscribe callbacks) | Subscribe and unsubscribe requests are enqueued as events for T6 to process. `SubscriptionRegistry` is mutated only by T6 to avoid concurrent modification. The `incremental` flag on `SubscriberHandle` is immutable after construction, so reads from IoThreads are safe. |

---

## Appendix: Updated SBE Field Values

| Field | Values |
|-------|--------|
| `MatchingEvent.eventType` | 1=ExecReport, 2=BookChanged (off-path), 3=PriceReference (session SPSC), 4=PhaseChange, 5=KillSwitchAck, **6=BookDelta (new, off-path)** |
| SBE template IDs | 1=MatchingCommand, 2=MatchingEvent, 3=PriceReference, 4=BookChanged, 5=RfqCommand, 6=RfqEvent, 7=AdminCommand, 8=AdminResponse, **9=BookDelta (new)** |
| Relay frame types | 0x01=SNAPSHOT, 0x02=DUMP_BEGIN, 0x03=DUMP_ENTRY, 0x04=DUMP_END, **0x05=DELTA (new)** |
| `UpdateAction` ordinals | 0=ADD (FIX MDUpdateAction=0 New), 1=MODIFY (FIX MDUpdateAction=1 Change), 2=DELETE (FIX MDUpdateAction=2 Delete) |

---

## Appendix: New Class Summary by Module

| Module | New class | Responsibility |
|--------|-----------|---------------|
| `market-api` | `BookDelta` | Accessor interface for per-level delta events |
| `market-api` | `UpdateAction` | Enum: ADD, MODIFY, DELETE (maps to FIX tag 279) |
| `market-matching` | `MutableBookDelta` | Mutable POJO implementing `BookDelta`; wraps pre-allocated `DirectBuffer` |
| `market-matching` | `BookDeltaBufferPool` | Per-instrument SPSC-based pool of `MutableBookDelta` instances; independent of `BookChangedBufferPool` |
| `market-marketdata` | `DeltaEncoder` | Encodes `35=X` body once per `BookDelta`; two-segment MDReqID split; independent encode buffer |
| `market-marketdata` | `RelayFrameDispatcher` | Routes relay channel frames (SNAPSHOT and DELTA) to the correct subscriber partitions by frame type and per-subscriber `incremental` flag |

## Appendix: Modified Class Summary

| Module | Modified class | Change |
|--------|----------------|--------|
| `market-matching` | `InstrumentProcessor` | Adds `BookDeltaBufferPool`, `maxDeltaEntries` config; emits `BookDelta` instead of `BookChanged` when eligible; falls back to `BookChanged` when `count > maxDeltaEntries` or feature disabled |
| `market-marketdata` | `BookChangeConsumer` | Adds delta drain path (`handleBookDelta`); dispatches `35=W` to incremental subscribers on `BookChanged` fallback; holds `DeltaEncoder` reference |
| `market-marketdata` | `DepthCacheEntry` | Adds `applyDelta(BookDelta)` method with `applyAdd`, `applyModify`, `applyDelete` helpers |
| `market-marketdata` | `SubscriberHandle` | Adds `boolean incremental` field (Decision D-4) |
| `market-marketdata` | `IoDispatcher` | Adds `dispatchDelta()` method filtering to incremental subscribers only |
| `market-marketdata` | `IoThread` | Adds `setDeltaPending()` with DELTA-to-SNAPSHOT coalescing; `PendingSlot` gains `slotType` discriminator and two-segment delta fields |
| `market-marketdata` | `MarketDataAcceptor` | Parses `MDUpdateType` (tag 265); rejects `MDUpdateType=1` when feature disabled; sends initial `35=W` baseline before registering incremental subscription in registry |
| `market-marketdata` | `RelayPublisher` | Adds `publishDelta()` method to write `0x05` DELTA frames to the relay channel |
| `market-app` | `MarketProperties` | Adds `Incremental` nested record: `enabled`, `maxDeltaEntries`, `deltaBufferSize`, `relay.deltaQueueCapacity` |
| `market-app` | `TopologyAConfiguration` / `TopologyBCConfiguration` | Wire `BookDeltaBufferPool` (per instrument), `DeltaEncoder`, `RelayFrameDispatcher` (relay role only) |
| `market-app` | `MarketConfigValidator` | Validates `maxDeltaEntries >= 1`; validates `deltaBufferSize >= computed minimum`; emits WARN if `incremental.enabled=true` and `relay.enabled=true` but `relay.deltaQueueCapacity` < `pool-size` |
