# Feature Implementation Design: 006 — Market Data

> Source: docs/system-design/features/006-market-data/
> Status: Design complete (requirements and design.md finalised; implementation pending)

---

## Summary

Feature 006 implements the market data broadcast layer: a FIX 4.4 acceptor on a dedicated port that publishes `MarketDataSnapshotFullRefresh` (MsgType=W) to subscribers after each book-changing operation. The three-stage architecture is: (1) the matching thread claims a pre-allocated `DirectBuffer` from a per-instrument pool, writes the depth snapshot, and enqueues the reference via a non-blocking SPSC queue; (2) a single `BookChangeConsumer` thread drains the queue, updates `DepthCacheStore`, and encodes the FIX body once per book change using a composed `FieldWriter` chain; (3) a configurable I/O thread pool fans out the pre-encoded bytes to subscribers, with per-subscriber coalescing for slow consumers. An optional time-series capture path offers the encoded data to a `SinkThread` via a separate non-blocking SPSC queue.

The design adds the `market-marketdata` module and three optional `market-sink-*` modules, along with new classes in `market-api` and `market-matching`, and configuration additions in `market-app`. No existing business-logic modules are modified; all additions follow the allocation-free hot-path and layer-isolation constraints from the constitution.

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-api` | New interfaces and types | `BookChanged` accessor interface, `FillEvent` record, `PhaseChangeEvent` record |
| `market-matching` | New/modified classes | `InstrumentProcessor` — new `BookChanged` publish path; `BookChangedBufferPool` (per instrument); `BookChangedLogWriter`; order-count tracking in `ClobMatchingEngine` |
| `market-marketdata` | New module (all new classes) | `BookChangeConsumer`, `DepthCacheEntry`, `DepthCacheStore`, `SubscriptionRegistry`, `SnapshotEncoder`, `SnapshotPublisher`, `MarketDataAcceptor`, `MarketDataLeaseHolder`, `IoDispatcher`, `IoThread`, `FieldWriter`, `DepthWriter`, `OrderCountWriter`, `LastTradeWriter`, `TradingStatusWriter`, `SessionStatsWriter`, `FieldGroup`, `TimeSeriesSink`, `MarketDataPoint`, `BatchingTimeSeriesSink`, `SinkThread`, `RelayChannel`, `RelayPublisher`, `DumpBroadcaster` |
| `market-sink-questdb` | New module | `QuestDbTimeSeriesSink`, `QuestDbSinkAutoConfiguration` |
| `market-sink-timescaledb` | New module | `TimescaleDbTimeSeriesSink`, `TimescaleDbSinkAutoConfiguration` |
| `market-sink-influxdb` | New module | `InfluxDbTimeSeriesSink`, `InfluxDbSinkAutoConfiguration` |
| `market-app` | Modified | `TopologyAConfiguration` / `TopologyBCConfiguration` — wires all market-data beans; `MarketConfigValidator` — adds `TRADING_STATUS` omission WARN and pool-size checks; `MarketProperties` — adds `MarketData` nested record |

---

## SBE Wire Format Changes

No new SBE templates are required. The `BookChanged` event is not SBE-encoded; it uses a custom binary layout in pre-allocated `DirectBuffer`s (pool-owned, not SBE-flyweighted). The buffer layout is defined in `api-contracts.md` §BookChanged and is read by `BookChangeConsumer` via the `BookChanged` accessor interface from `market-api`.

The existing `MatchingEvent` (templateId=2, 52 bytes) and `PriceReference` (templateId=3, 24 bytes) SBE schemas are unchanged. The `FillEvent` consumed by the market-data layer is a plain Java record (not SBE) in Topology A and is sourced from the matching layer's event output in Topology B/C.

### BookChanged Buffer Layout (existing, referenced by this feature)

| Field | Type | Size | Notes |
|-------|------|------|-------|
| Sequence number | int64 | 8 bytes | Per-instrument monotonic counter; encoded as FIX tag 83 (`RptSeq`) |
| Instrument identity | int32 | 4 bytes | |
| Bid level count | uint8 | 1 byte | Number of bid levels written (≤ `depth`) |
| Ask level count | uint8 | 1 byte | Number of ask levels written (≤ `depth`) |
| Padding | — | 2 bytes | Alignment |
| Bid prices | int64[] | bidCount × 8 bytes | Best bid first, descending |
| Bid quantities | int64[] | bidCount × 8 bytes | Aggregate quantity per level |
| Ask prices | int64[] | askCount × 8 bytes | Best ask first, ascending |
| Ask quantities | int64[] | askCount × 8 bytes | Aggregate quantity per level |
| Bid order counts | int32[] | bidCount × 4 bytes | `ORDER_COUNT` group only; absent otherwise |
| Ask order counts | int32[] | askCount × 4 bytes | `ORDER_COUNT` group only; absent otherwise |
| Padding | — | 0–4 bytes | `ORDER_COUNT` group only; alignment |

**Buffer size formula:**
- `ORDER_COUNT` disabled: `16 + depth × 32` bytes max
- `ORDER_COUNT` enabled: `16 + depth × 40` bytes max (plus up to 4-byte alignment pad)

The pool buffer allocated per instrument at startup must use whichever formula applies to the configured `market.market-data.fields`.

### Internal Relay Channel Frame Format (new)

The relay channel carries two frame types distinguished by a one-byte type prefix. No SBE is used; this is a custom lightweight framing:

| Frame type | Byte value | Payload |
|-----------|-----------|---------|
| `SNAPSHOT` | `0x01` | `[instrumentId: int32][bodyLength: int32][encodedBody: byte[bodyLength]]` |
| `DUMP_BEGIN` | `0x02` | _(no payload)_ |
| `DUMP_ENTRY` | `0x03` | `[instrumentId: int32][bodyLength: int32][encodedBody: byte[bodyLength]]` |
| `DUMP_END` | `0x04` | _(no payload)_ |

---

## New Classes

### `market-api` — `BookChanged` Interface

**Package:** `com.soliscode.market.api`
**Purpose:** Accessor interface over a pre-allocated `DirectBuffer` holding a depth snapshot. Decouples `BookChangeConsumer` from the concrete buffer type.
**Thread safety:** Single-writer (matching thread writes); single-reader (market-data consumer thread reads). Ownership transferred via SPSC queue. Never accessed concurrently.

```java
public interface BookChanged {
    long   sequenceNumber();
    int    instrumentId();
    int    bidLevelCount();
    int    askLevelCount();
    long   bidPrice(int level);
    long   bidQuantity(int level);
    long   askPrice(int level);
    long   askQuantity(int level);
    // ORDER_COUNT group only (returns 0 when group disabled)
    int    bidOrderCount(int level);
    int    askOrderCount(int level);
}
```

`MutableBookChanged` (in `market-matching`) implements this interface by wrapping a `DirectBuffer`; field reads are direct buffer reads — no allocation, no copy.

### `market-api` — `FillEvent` Record

**Package:** `com.soliscode.market.api`
**Purpose:** Carries fill-price and fill-quantity from the matching/RFQ layer to the market-data thread for `LAST_TRADE` and `SESSION_STATS` field-group updates.

```java
public record FillEvent(
    int  instrumentId,
    long fillPrice,    // fixed-point × 10⁹
    long fillQty
) {}
```

Both `InstrumentProcessor` (CLOB fills) and `RfqTradeReporter` (RFQ trade prints) produce `FillEvent` records. The queue type injected into `BookChangeConsumer` is `MessagePassingQueue<FillEvent>` — `MpscArrayQueue` when both producers are active, `SpscArrayQueue` when only one source is active.

### `market-api` — `PhaseChangeEvent` Record

**Package:** `com.soliscode.market.api`
**Purpose:** Delivers instrument trading-state transitions to the market-data thread for `TRADING_STATUS` and `SESSION_STATS` session-reset updates.

```java
public record PhaseChangeEvent(
    int instrumentId,
    int tradingStatus  // maps to FIX SecurityTradingStatus (tag 326) values
) {}
```

`InstrumentStateStore` (market-matching/market-session) publishes these events to the market-data thread via `SpscArrayQueue<PhaseChangeEvent>`.

### `market-matching` — `BookChangedBufferPool`

**Package:** `com.soliscode.market.matching`
**Purpose:** Per-instrument pre-allocated pool of `DirectBuffer`s for the `BookChanged` ownership protocol. Two `SpscArrayQueue`s: one from matching thread to market-data thread (the BookChanged queue), one from market-data thread to matching thread (the pool return queue).
**Thread safety:** Strictly SPSC per queue. The matching thread is the sole producer of the BookChanged queue and the sole consumer of the pool return queue; the market-data thread is the sole consumer of the BookChanged queue and the sole producer of the pool return queue.

```java
public class BookChangedBufferPool {
    // pool.poll() — claim a buffer (matching thread)
    // bookChangedQueue.offer(buf) — enqueue filled buffer (matching thread)
    // bookChangedQueue.poll() — drain (market-data thread)
    // pool.offer(buf) — return buffer (market-data thread)
}
```

Capacity: `market.market-data.pool-size` (default 4, minimum 2) buffers per instrument. Buffer size computed at startup from `ORDER_COUNT` field-group presence and configured `depth`.

### `market-marketdata` — `BookChangeConsumer`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Single-threaded event loop. Drains `BookChanged` buffers from the matching layer, fill events, and phase-change events. Updates `DepthCacheStore`. Encodes and dispatches snapshots. Releases buffers. Thread: `md-consumer` (T6).

Processing order per loop iteration:
1. Drain fill-event queue → update `DepthCacheEntry.lastPx`/`lastQty`/session-stats fields → re-encode and dispatch if subscribers exist
2. Drain phase-change queue → update `DepthCacheEntry.tradingStatus` / reset session-stats → re-encode and dispatch if subscribers exist
3. Drain `BookChanged` buffers → update depth arrays → encode once → dispatch via `IoDispatcher` → release buffer to pool → offer `MarketDataPoint` to sink queue

The `leaseHolder.isHeld()` check gates all encoding and dispatching. In standby role, `DepthCacheStore` is kept current but no FIX output is produced.

### `market-marketdata` — `DepthCacheEntry`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Pre-allocated per-instrument depth state. Holds bid/ask price and quantity arrays (length = `depth`), and optional arrays/fields for enabled field groups. All updates are in-place array overwrites — no allocation after construction.

Fields:
- `DEPTH` (always): `int bidCount`, `int askCount`, `long[] bidPrices`, `long[] bidQtys`, `long[] askPrices`, `long[] askQtys`, `String symbol`
- `ORDER_COUNT` (optional): `int[] bidOrderCounts`, `int[] askOrderCounts` (null when disabled)
- `LAST_TRADE` (optional): `long lastPx`, `long lastQty`
- `TRADING_STATUS` (optional): `int tradingStatus`
- `SESSION_STATS` (optional): `long highPx`, `long lowPx`, `long openPx`, `long closePx`, `long totalVolume`

Key methods: `updateFromBookChanged(BookChanged)`, `updateFromFill(long fillPrice, long fillQty)`, `updateTradingStatus(int status)`, `resetSessionStats()`, `setClosePx(long price)`.

### `market-marketdata` — `DepthCacheStore`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Container for all `DepthCacheEntry` instances. Backed by `Int2ObjectHashMap<DepthCacheEntry>` (Agrona) keyed on `instrumentId` (int32). Initialised at startup with one entry per configured instrument.
**Thread safety:** Accessed only by the `BookChangeConsumer` thread (T6). No synchronisation required.

### `market-marketdata` — `SnapshotEncoder`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Encodes the FIX body of `MarketDataSnapshotFullRefresh` (MsgType=W) once per book change. Maintains a pre-allocated `byte[]` encode buffer (one per encoder instance, sized at startup). Assembles a composed `List<FieldWriter>` at construction based on configured field groups; invokes each writer in order on every encode call with no per-message branching.
**Thread safety:** Accessed only by the `BookChangeConsumer` thread.

Construction sequence:
```
writers = [DepthWriter]  // always present
if ORDER_COUNT in fields: writers.add(OrderCountWriter)
if LAST_TRADE in fields:  writers.add(LastTradeWriter)
if TRADING_STATUS in fields: writers.add(TradingStatusWriter)
if SESSION_STATS in fields: writers.add(SessionStatsWriter)
```

Per-encode hot path: iterates `writers` list with one `FieldWriter.write()` call per group; returns reference to the shared encode buffer and stores `lastEncodedLength`. The encode buffer is not safe to hand to multiple threads; `IoDispatcher` copies bytes into per-subscriber slots before the next encode overwrites the buffer.

### `market-marketdata` — `FieldWriter` Interface and Implementations

**Package:** `com.soliscode.market.marketdata`
**Purpose:** `@FunctionalInterface` — appends FIX tag-value pairs for one field group to the encode buffer.

```java
@FunctionalInterface
public interface FieldWriter {
    int write(byte[] buffer, int offset, DepthCacheEntry entry);
    // Returns new offset (offset + bytes written)
}
```

Implementations:

| Class | Field group | FIX tags written |
|-------|------------|-----------------|
| `DepthWriter` | `DEPTH` (always) | 55 (Symbol), 83 (RptSeq), 268 (NoMDEntries), then per-level: 269 (MDEntryType), 270 (MDEntryPx), 271 (MDEntrySize) |
| `OrderCountWriter` | `ORDER_COUNT` | 346 (NumberOfOrders) appended to each depth entry |
| `LastTradeWriter` | `LAST_TRADE` | Additional MDEntry: 269=2 (Trade), 270 (lastPx), 271 (lastQty); omitted if `lastPx == 0` |
| `TradingStatusWriter` | `TRADING_STATUS` | 326 (SecurityTradingStatus) as a top-level field |
| `SessionStatsWriter` | `SESSION_STATS` | Additional entries: 269=7 (High), 269=8 (Low), 269=4 (Opening), 269=5 (Closing), 269=B (TradeVolume); entries with zero price omitted |

`DepthWriter` is responsible for price formatting (fixed-point int64 at × 10⁹ → ASCII decimal string at full precision, trailing zeros dropped, e.g. `1230000000` → `"1.23"`, `99515625000` → `"99.515625"`). Price formatting is the dominant encode cost; all other writers are comparatively trivial.

### `market-marketdata` — `FieldGroup` Enum

**Package:** `com.soliscode.market.marketdata`
```java
public enum FieldGroup { DEPTH, ORDER_COUNT, LAST_TRADE, TRADING_STATUS, SESSION_STATS }
```

Parsed from `market.market-data.fields` config list at startup. `DEPTH` is always included regardless of config.

### `market-marketdata` — `SubscriptionRegistry`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Tracks active `(sessionId, instrumentId)` subscription pairs. Primary index `Map<Integer, List<SubscriberHandle>>` keyed on `instrumentId` (hot-path optimised: iterating all subscribers for a given instrument on each book change). Secondary index `Map<Integer, Set<Integer>>` keyed on `sessionId` (cleanup on disconnect).
**Thread safety:** Mutations (subscribe, unsubscribe, disconnect cleanup) are enqueued by `MarketDataAcceptor` and processed within the `BookChangeConsumer` event loop, avoiding concurrent modification. `SubscriberHandle` holds `ioThreadIndex` and `subscriberIndex` assigned at subscribe time.

### `market-marketdata` — `IoDispatcher`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Distributes pre-encoded snapshot body bytes to I/O threads after each encode. For each book change: iterates subscribers for the instrument; calls `IoThread.setPending()` for each subscriber's owning thread (copying bytes into the slot). After all copies complete, calls `thread.signal()` on each affected `IoThread` via an `AtomicInteger.set()` volatile write to establish happens-before.
**Thread safety:** Called only from `BookChangeConsumer` thread. `IoThread.setPending()` is the cross-thread write; visibility guaranteed by the subsequent volatile signal write.

### `market-marketdata` — `IoThread`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** One of `market.market-data.io-threads` threads. Owns a disjoint partition of subscribers (assigned at subscribe time using least-loaded strategy, tie-breaking by lowest index). Maintains per-subscriber pending slots `pendingBody[subscriberIndex][instrumentId]` (byte arrays, pre-allocated).

Key behaviours:
- **Slot overwrite (coalescing):** If a slot contains an unwritten previous snapshot when `setPending()` is called, the new bytes overwrite the old; `market.data.subscriber.coalesced` counter is incremented.
- **Non-blocking socket writes:** `WritableByteChannel.write()` with non-blocking mode. On `EAGAIN`/incomplete write, the slot is left populated for retry on next cycle.
- **Per-session FIX framing:** I/O thread prepends `BeginString` (8), `BodyLength` (9), `MsgType=W` (35), `SenderCompID` (49), `TargetCompID` (56), `MsgSeqNum` (34), `SendingTime` (52) and appends `CheckSum` (10) around the shared body bytes. These per-session fields are computed at write time.
- **Round-robin write order:** `writeStartOffset` rotates each cycle for fairness.
- **Signal mechanism:** Wakes on `AtomicInteger.get()` volatile read detecting a new sequence number from `IoDispatcher`.

Thread name: `md-io-{N}`.

### `market-marketdata` — `SnapshotPublisher`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Sends `MarketDataSnapshotFullRefresh` directly to a single subscriber session. Used for initial subscription snapshots (on subscribe or reconnect) from `DepthCacheStore`. Calls `leaseHolder.isHeld()` immediately before each FIX write; suppresses the write and logs WARN if the check fails.

This class encodes on-demand via `SnapshotEncoder` (separate from the `BookChangeConsumer` encode path) and writes directly to the subscriber's QFJ session. It is not part of the high-frequency fan-out path.

### `market-marketdata` — `MarketDataAcceptor`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** QuickFIX/J `Application` implementation for the market-data FIX acceptor on port `market.market-data.port`. Handles `MarketDataRequest` (V) subscribe/unsubscribe. Validates limits (`max-subscriptions-per-session`, `max-symbols-per-request`). Enqueues subscription change events for `BookChangeConsumer` to process (avoiding concurrent modification of `SubscriptionRegistry`). Started only when the lease is held.

Subscription lifecycle in `onMessage()`:
1. Parse `SubscriptionRequestType` (tag 263): 1=Subscribe, 2=Unsubscribe
2. Validate `max-symbols-per-request` limit (reject entire request if exceeded)
3. For each `NoRelatedSym` entry: resolve symbol via `InstrumentRegistry`; unknown symbol → `MarketDataRequestReject` (Y), `MDReqRejReason=0`
4. Validate `max-subscriptions-per-session` limit (reject if exceeded; existing subscriptions unaffected)
5. Subscribe: add to `SubscriptionRegistry`, assign to least-loaded `IoThread`, send immediate snapshot from `DepthCacheStore`
6. Unsubscribe: remove from `SubscriptionRegistry`, decrement `IoThread` subscriber count

On `onLogout()`: remove all subscriptions for the session; decrement subscriber counts.

### `market-marketdata` — `MarketDataLeaseHolder`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Wraps `LeaseManager` (from `market-api`) with lease key `market/market-data/lease`. Heartbeats on background thread `md-lease-heartbeat` (T16). Exposes `isHeld()` and `currentFencingToken()` to gate acceptor startup and snapshot publishing. In Topology A, wraps `InMemoryLeaseManager` (always held, no background thread created).

### `market-marketdata` — `TimeSeriesSink` Interface

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Pluggable sink for time-series capture. Defined in `market-marketdata` (not `market-api`) to keep time-series concerns out of the shared dependency root. Implemented by optional `market-sink-*` modules.

```java
public interface TimeSeriesSink {
    void write(MarketDataPoint point);
    void writeBatch(java.util.List<MarketDataPoint> points);
    void flush();
    void close();
}
```

### `market-marketdata` — `MarketDataPoint` Record

**Package:** `com.soliscode.market.marketdata`

```java
public record MarketDataPoint(
    long instrumentId,
    long timestampNanos,
    int  bidCount,
    int  askCount,
    long[] bidPrices,
    long[] bidQtys,
    long[] askPrices,
    long[] askQtys,
    int[]  bidOrderCounts,   // null if ORDER_COUNT disabled
    int[]  askOrderCounts,   // null if ORDER_COUNT disabled
    long lastPx,             // 0 if LAST_TRADE disabled
    long lastQty,            // 0 if LAST_TRADE disabled
    int  tradingStatus,      // 0 if TRADING_STATUS disabled
    long highPx,             // 0 if SESSION_STATS disabled
    long lowPx,              // 0 if SESSION_STATS disabled
    long openPx,             // 0 if SESSION_STATS disabled
    long closePx,            // 0 if SESSION_STATS disabled
    long totalVolume         // 0 if SESSION_STATS disabled
) {}
```

### `market-marketdata` — `BatchingTimeSeriesSink`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Wraps any `TimeSeriesSink`. Accumulates `MarketDataPoint` instances in a buffer; flushes on count threshold (`batch-size`) or time threshold (`flush-interval-ms`). Called only from `SinkThread` (single-threaded; no synchronisation required).

### `market-marketdata` — `SinkThread`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Dedicated thread (`sink-thread`, T17) draining the SPSC queue between the market-data thread and `BatchingTimeSeriesSink`. Polls the queue, calls `BatchingTimeSeriesSink.write()` per point, and calls `checkTimeFlush()` on each loop iteration for time-based flushing. Only created when `market.market-data.sink.enabled=true`. Thread name: `sink-thread`.

### `market-marketdata` — `RelayChannel` Interface and Implementations

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Internal channel between primary and relay processes in Topology B/C relay mode. Two implementations: `ChronicleRelayChannel` (co-located, shared memory) and `TcpRelayChannel` (cross-host).

```java
public interface RelayChannel {
    boolean publish(int instrumentId, byte type, byte[] body, int offset, int length);
    boolean poll(RelayMessageHandler handler);
    void close();
}

@FunctionalInterface
public interface RelayMessageHandler {
    void onMessage(byte type, int instrumentId, byte[] body, int offset, int length);
}
```

### `market-marketdata` — `RelayPublisher`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Used by the primary process to write pre-encoded snapshot bodies and dump frames to the `RelayChannel`. One write per book change regardless of relay count. Wraps `RelayChannel.publish()` with the `SNAPSHOT` (0x01) type byte.

### `market-marketdata` — `DumpBroadcaster`

**Package:** `com.soliscode.market.marketdata`
**Purpose:** Called by `BookChangeConsumer` on the market-data thread at the interval configured by `market.market-data.relay.dump-interval-ms` (default 5000 ms). Iterates all instruments in `DepthCacheStore` and writes `DUMP_BEGIN` → N × `DUMP_ENTRY` → `DUMP_END` frames to the `RelayChannel`. Because it runs on the same thread that owns `DepthCacheStore`, no locking is required. Only active when `relay.role=primary`.

### `market-marketdata` — `RelayConsumer` Upstream Connection Loss Handling (Rule D-09b)

When running in `relay` role, `RelayConsumer` monitors upstream `TcpRelayChannel` connection health. If the upstream connection has been unavailable for more than `market.market-data.relay.upstream-stale-timeout-ms` (default 10,000 ms):

1. Close all active subscriber FIX sessions with `Logout` (Text="Relay upstream unavailable")
2. Reconnect to the upstream primary
3. Queue `MarketDataRequest` messages received during the reconnect phase in a bounded `pre-ready-queue` (capacity: `market.market-data.relay.pre-ready-queue-capacity`, default 64)
4. If the pre-ready queue overflows, respond with `MarketDataRequestReject` (Text="Relay reconnecting")
5. On successful reconnect, request a full dump from the primary, populate `DepthCacheStore`, then drain the pre-ready queue (re-subscribe queued requests)

### `market-marketdata` — `BookChangedBufferPool` Leak Detection

Pool leak detection: if a buffer is held for longer than `market.market-data.max-buffer-hold-ms` (default 5,000 ms) without being released, the pool emits a WARN log entry identifying the buffer slot and the last known holder thread. This aids diagnosis of pool exhaustion under subscriber back-pressure. Implemented via a version counter per slot; `BookChangeConsumer` checks slot ages on each drain cycle.

### `market-sink-questdb` — `QuestDbTimeSeriesSink`

**Package:** `com.soliscode.market.sink.questdb`
**Purpose:** `TimeSeriesSink` implementation using QuestDB ILP (InfluxDB Line Protocol) over TCP. Writes via the QuestDB Java client `Sender` API with batched ILP frames. Schema is auto-created by QuestDB on first write.

### `market-sink-questdb` — `QuestDbSinkAutoConfiguration`

**Package:** `com.soliscode.market.sink.questdb`
**Purpose:** `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="questdb")`. Creates and exposes `QuestDbTimeSeriesSink` as a `TimeSeriesSink` bean. Registered via `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.

### `market-sink-timescaledb` — `TimescaleDbTimeSeriesSink`

**Package:** `com.soliscode.market.sink.timescaledb`
**Purpose:** `TimeSeriesSink` using JDBC batch inserts to a TimescaleDB hypertable. Schema created by Flyway migration (`V_MD__create_market_data.sql`): `CREATE TABLE market_data (time TIMESTAMPTZ, instrument_id INTEGER, ...)` + `SELECT create_hypertable('market_data', 'time')`. Batch insert via `PreparedStatement.addBatch()` / `executeBatch()`.

### `market-sink-timescaledb` — `TimescaleDbSinkAutoConfiguration`

**Package:** `com.soliscode.market.sink.timescaledb`
**Purpose:** `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="timescaledb")`.

### `market-sink-influxdb` — `InfluxDbTimeSeriesSink`

**Package:** `com.soliscode.market.sink.influxdb`
**Purpose:** `TimeSeriesSink` using InfluxDB v2 HTTP API (`/api/v2/write`) with Line Protocol. Uses `WriteApiBlocking.writeRecords()`. Schema-on-write: InfluxDB auto-creates measurements, tags, and fields.

### `market-sink-influxdb` — `InfluxDbSinkAutoConfiguration`

**Package:** `com.soliscode.market.sink.influxdb`
**Purpose:** `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="influxdb")`.

---

## Modified Classes

### `market-matching` — `InstrumentProcessor`

**Change:** After each book-changing operation, publish a `BookChanged` event to the market-data layer.

Publish path (on matching thread, allocation-free):
```
after book-changing operation:
  1. DirectBuffer buf = bookChangedBufferPool.pool().poll()
     if null: increment market.data.book_changed.dropped; log rate-limited WARN; return
  2. Write depth snapshot into buf:
       buf[0..7]  = sequenceNumber (monotonically incrementing long, per instrument)
       buf[8..11] = instrumentId
       buf[12]    = bidLevelCount
       buf[13]    = askLevelCount
       buf[14..15] = 0 (padding)
       iterate SortedLongKeyMap bids (top depth levels, descending) -> write prices, qtys
       iterate SortedLongKeyMap asks (top depth levels, ascending)  -> write prices, qtys
       if ORDER_COUNT enabled: write per-level order counts
  3. bookChangedBufferPool.bookChangedQueue().offer(buf)
     if offer fails: pool.offer(buf); increment dropped counter; return
```

Additionally, when `LAST_TRADE` or `SESSION_STATS` field groups are enabled, `InstrumentProcessor` publishes a `FillEvent` to the `fillEventQueue` (injected SPSC) after each fill that produces an execution. When `TRADING_STATUS` or `SESSION_STATS` are enabled, `InstrumentStateStore` publishes `PhaseChangeEvent`s to the `phaseChangeQueue`.

**Depth-range guard (Rule D-08):** `BookChanged` events are only emitted for fills that affect price levels within the configured market depth. Before emitting, `InstrumentProcessor` checks whether the filled price level is within the top `depth` levels of the bid or ask side. Fills at levels deeper than `depth` do not produce `BookChanged` events. This reduces spurious events for fills deep in the book and avoids unnecessary market-data thread work.

**FOK zero-fill suppression (Rule D-02):** A FOK order that produces zero fills does not generate a `BookChanged` event — the book was not modified. `InstrumentProcessor` checks the fill count after `submit()` returns; if zero and the order type is FOK, `BookChanged` emission is skipped.

**CancelAll coalescing:** During a `CancelAll` command, individual order cancellations suppress their own `BookChanged` events. A single coalesced `BookChanged` is emitted per instrument after all cancels for that instrument complete. The `InstrumentProcessor` tracks an `inCancelAll` flag per instrument to implement this coalescing.

**Order count tracking (ORDER_COUNT field group):** If `ORDER_COUNT` is enabled, `ClobMatchingEngine` must maintain a per-price-level order count. This count is stored alongside each `ArrayDeque<OrderEntry>` in the `SortedLongKeyMap`. The count is incremented on order add and decremented on order remove/fill. The matching layer's key structure (`SortedLongKeyMap<PriceLevelEntry>`) is modified: `PriceLevelEntry` holds both the `ArrayDeque<OrderEntry>` and an `int orderCount`. No additional pool or allocation is required; the count is a plain `int` field in the existing (or new) `PriceLevelEntry` wrapper.

### `market-matching` — `ClobMatchingEngine`

**Change:** If `ORDER_COUNT` is enabled, wrap the per-price-level `ArrayDeque<OrderEntry>` in a `PriceLevelEntry` that also holds `int orderCount`. Increment on `addLast()`; decrement on `poll()` / remove. The count is written into the `BookChanged` buffer by `InstrumentProcessor` during depth traversal.

### `market-app` — `MarketConfigValidator`

**Changes:**
1. If `TRADING_STATUS` is not in `market.market-data.fields`, emit WARN at startup:
   `"TRADING_STATUS field group not enabled: instrument halt, suspend, and phase-change events will not be broadcast to market data subscribers. ..."`
   This is a WARN, not a FATAL — process starts normally.
2. Validate `market.market-data.pool-size >= 2` (minimum enforced, default 4).
3. Validate `market.market-data.depth >= 1`.
4. Validate `market.market-data.io-threads >= 1`.
5. Validate `market.market-data.relay.*` keys are present when `relay.enabled=true`.
6. Validate relay depth: if `relay.role=relay`, validate that the configured upstream host identifies as `role=primary` (checked at startup before accepting connections).

### `market-app` — `MarketProperties`

**Change:** Add `MarketData` nested record:

```java
public record MarketData(
    int port,
    int depth,
    int poolSize,
    int queueCapacity,
    int ioThreads,
    List<FieldGroup> fields,
    Relay relay,
    Sink sink,
    Integer maxSubscriptionsPerSession,  // null = unlimited
    Integer maxSymbolsPerRequest         // null = unlimited
) {
    public record Relay(
        boolean enabled,
        String role,
        String channel,
        Integer count,
        int dumpIntervalMs,
        int preReadyQueueCapacity,
        String upstreamHost,
        Integer upstreamPort,
        Integer maxSubscribers
    ) {}

    public record Sink(
        boolean enabled,
        String type,
        int batchSize,
        int flushIntervalMs,
        int queueCapacity,
        int retentionDays,
        QuestDbConfig questdb,
        TimescaleDbConfig timescaledb,
        InfluxDbConfig influxdb
    ) {}
}
```

### `market-app` — `TopologyAConfiguration` / `TopologyBCConfiguration`

**Changes (Topology A wiring):**
- Construct one `BookChangedBufferPool` per instrument (pool queue: `SpscArrayQueue`; BookChanged queue: `SpscArrayQueue`).
- Wire `BookChangedBufferPool` into `InstrumentProcessor` instances.
- Construct `DepthCacheStore` with one `DepthCacheEntry` per configured instrument.
- Construct `SnapshotEncoder` with configured `FieldGroup` set and max buffer size.
- Construct `SubscriptionRegistry`.
- Construct `IoDispatcher` and `IoThread` array (count = `io-threads`).
- Construct `SnapshotPublisher`.
- Construct `MarketDataLeaseHolder` (wrapping `InMemoryLeaseManager` in Topology A).
- Construct `BookChangeConsumer` with all dependencies injected.
- If `LAST_TRADE` or `SESSION_STATS` enabled: create `fillEventQueue` (`SpscArrayQueue` for single-source Topology A; `MpscArrayQueue` if RFQ enabled); inject into `InstrumentProcessor` and `RfqTradeReporter`.
- If `TRADING_STATUS` or `SESSION_STATS` enabled: create `phaseChangeQueue` (`SpscArrayQueue`); inject into `InstrumentStateStore` and `BookChangeConsumer`.
- If `sink.enabled=true`: create sink SPSC queue, `BatchingTimeSeriesSink`, `SinkThread`, and auto-configured `TimeSeriesSink` bean.
- Construct `MarketDataAcceptor` on separate QFJ acceptor config (port `market.market-data.port`).

**Topology B/C differences:** `BookChanged` events travel via Chronicle Queue log rather than in-memory SPSC queue. `BookChangeConsumer` uses `BookChangedLogTransport` (Chronicle Queue tailer). `MarketDataLeaseHolder` wraps `EtcdLeaseManager`. If `relay.enabled=true`, construct and wire `RelayPublisher`, `DumpBroadcaster`, and `RelayChannel` implementation.

---

## Data Flow

### Primary Path: Book Change to Subscriber

```
[InstrumentProcessor — matching thread T5]
    book-changing operation completes
    BookChangedBufferPool.pool().poll()  → DirectBuffer buf
    Write depth snapshot into buf (O(depth) traversal of SortedLongKeyMap)
    BookChangedBufferPool.bookChangedQueue().offer(buf)
        |
        | SpscArrayQueue<DirectBuffer> (Topology A)
        | Chronicle Queue log (Topology B)
        | Aeron (Topology C)
        v
[BookChangeConsumer — md-consumer thread T6]
    drainBookChangedEvents():
        buf = bookChangedQueue.poll()
        entry = depthCacheStore.get(buf.instrumentId())
        entry.updateFromBookChanged(buf)
        encoded = snapshotEncoder.encode(instrumentId, entry)
        ioDispatcher.dispatch(instrumentId, encoded, length)
        sinkQueue.offer(MarketDataPoint)  [optional]
        pool.offer(buf)
        |
        | IoDispatcher.dispatch():
        |   for each subscriber in registry.subscribersFor(instrumentId):
        |       ioThread.setPending(subIdx, instrumentId, encoded, length)
        |       [copies bytes into slot; overwrites if slot dirty → coalesced counter]
        |   for each affected IoThread: thread.signal()  [AtomicInteger.set()]
        v
[IoThread N — md-io-{N} thread]
    observes signal (AtomicInteger.get() volatile read → happens-before)
    for each subscriber in partition (rotated start offset for fairness):
        if slot.dirty:
            write FIX header (BeginString, BodyLength, MsgType=W, SenderCompID,
                              TargetCompID, MsgSeqNum, SendingTime)
            write slot.body[0..length]  (shared encode body)
            write FIX trailer (CheckSum)
            if EAGAIN: leave slot dirty (retry next cycle)
            else: slot.dirty = false
```

### Secondary Path: Fill Event to LAST_TRADE / SESSION_STATS Update

```
[InstrumentProcessor or RfqTradeReporter]
    fillEventQueue.offer(FillEvent(instrumentId, fillPx, fillQty))
        |
        v
[BookChangeConsumer — md-consumer thread T6]
    drainFillEvents():
        FillEvent e = fillEventQueue.poll()
        entry = depthCacheStore.get(e.instrumentId())
        if LAST_TRADE or SESSION_STATS enabled:
            entry.updateFromFill(e.fillPrice(), e.fillQty())
        if registry has subscribers for instrument:
            encoded = snapshotEncoder.encode(instrumentId, entry)
            ioDispatcher.dispatch(instrumentId, encoded, length)
```

### Secondary Path: Phase Change to TRADING_STATUS / SESSION_STATS Reset

```
[InstrumentStateStore]
    phaseChangeQueue.offer(PhaseChangeEvent(instrumentId, tradingStatus))
        |
        v
[BookChangeConsumer — md-consumer thread T6]
    drainPhaseChangeEvents():
        PhaseChangeEvent e = phaseChangeQueue.poll()
        entry = depthCacheStore.get(e.instrumentId())
        if TRADING_STATUS enabled:
            entry.updateTradingStatus(e.tradingStatus())
        if SESSION_STATS enabled and phase = PRE_OPEN → OPENING_AUCTION or CONTINUOUS:
            entry.resetSessionStats()
        if SESSION_STATS enabled and phase = CLOSING_AUCTION → POST_CLOSE:
            entry.setClosePx(lastAuctionPrice)
        if registry has subscribers for instrument:
            encoded = snapshotEncoder.encode(instrumentId, entry)
            ioDispatcher.dispatch(instrumentId, encoded, length)
```

### Subscription Path: On Subscribe

```
[MarketDataAcceptor — QFJ session thread]
    MarketDataRequest (V) with SubscriptionRequestType=1 received
    validate max-symbols-per-request; if exceeded: MarketDataRequestReject (Y)
    for each NoRelatedSym:
        instrumentId = instrumentRegistry.resolve(symbol)
        if unknown: MarketDataRequestReject (Y), MDReqRejReason=0
        validate max-subscriptions-per-session; if exceeded: MarketDataRequestReject (Y)
        enqueue SubscribeEvent to BookChangeConsumer event queue
[BookChangeConsumer — processes SubscribeEvent]
    assign subscriber to least-loaded IoThread (fewest subscribers; tie: lowest index)
    registry.subscribe(sessionId, instrumentId, handle)
    snapshotPublisher.publishSnapshot(depthCacheStore.get(instrumentId), sessionId)
```

### Relay Path (Topology B/C, primary role)

```
[BookChangeConsumer — primary process, md-consumer thread T6]
    after encode:
    relayPublisher.publish(instrumentId, encoded, length)
        |
        v
[RelayChannel] (Chronicle Queue or TCP)
        |
        v
[Relay process N — RelayConsumer thread]
    poll RelayChannel
    if SNAPSHOT frame:
        localDepthCache.put(instrumentId, encodedBody)
        for each subscriber in local registry for instrumentId:
            ioThread.setPending(subIdx, instrumentId, encodedBody, length)
        signal local IoThreads
    if DUMP_BEGIN frame: enter dump-ingestion state
    if DUMP_ENTRY frame: buffer locally
    if DUMP_END frame: atomically replace local DepthCache; transition to ready state
```

### Sink Path (optional)

```
[BookChangeConsumer — md-consumer thread T6]
    after each encode:
    MarketDataPoint point = new MarketDataPoint(...)
    sinkQueue.offer(point)  // SpscArrayQueue; drop if full, increment sink.dropped
        |
        v
[SinkThread — sink-thread T17]
    while running:
        MarketDataPoint p = sinkQueue.poll()
        if p != null: batchingSink.write(p)
        batchingSink.checkTimeFlush()
        [BatchingTimeSeriesSink.write(): buffer.add(p); if buffer.size() >= batchSize: flush]
        [BatchingTimeSeriesSink.checkTimeFlush(): if elapsed >= flushIntervalMs: flush]
        [flush: delegate.writeBatch(buffer); buffer.clear()]
```

---

## Configuration

All properties are bound into `MarketProperties.MarketData` by `@ConfigurationProperties(prefix="market.market-data")` in `market-app`.

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `market.market-data.port` | int | 9877 | FIX 4.4 acceptor port for market data (separate from order-entry) |
| `market.market-data.depth` | int (≥ 1) | 1 | Price levels per side in snapshots; server-wide; FIX tag 264 ignored |
| `market.market-data.pool-size` | int (≥ 2) | 4 | Pre-allocated `DirectBuffer` pool size per instrument |
| `market.market-data.queue-capacity` | int (power-of-two) | 16 | `BookChanged` SPSC queue capacity per instrument |
| `market.market-data.io-threads` | int (≥ 1) | 1 | I/O thread pool size |
| `market.market-data.fields` | `List<FieldGroup>` | `[DEPTH]` | Field groups in snapshots; `DEPTH` always implicitly included |
| `market.market-data.max-subscriptions-per-session` | Integer | null | Per-session active subscription cap; null = unlimited |
| `market.market-data.max-symbols-per-request` | Integer | null | Per-request `NoRelatedSym` cap; null = unlimited |
| `market.market-data.heartbeat-interval-seconds` | int | 30 | FIX heartbeat interval (tag 108) advertised by the market-data acceptor |
| `market.market-data.max-buffer-hold-ms` | int | 5000 | Pool leak detection threshold: WARN emitted if a buffer slot is held longer than this without release |
| `market.market-data.relay.enabled` | boolean | `false` | Enable fan-out relay tree |
| `market.market-data.relay.role` | `primary` / `relay` | — | Required when `relay.enabled=true` |
| `market.market-data.relay.channel` | URI string | — | `chronicle:///path` or `tcp://host:port` |
| `market.market-data.relay.count` | Integer | — | Relay count (informational only; not enforced) |
| `market.market-data.relay.dump-interval-ms` | int (≥ 1) | 5000 | Primary dump broadcast interval |
| `market.market-data.relay.pre-ready-queue-capacity` | int (≥ 1) | 64 | Pre-ready `MarketDataRequest` queue size per relay |
| `market.market-data.relay.upstream-host` | string | — | Required when `relay.role=relay` |
| `market.market-data.relay.upstream-port` | int | — | Required when `relay.role=relay` |
| `market.market-data.relay.upstream-stale-timeout-ms` | int | 10000 | Relay upstream connection loss threshold: after this duration, close all subscriber sessions and reconnect (Rule D-09b) |
| `market.market-data.relay.max-subscribers` | int | — | Max FIX sessions per relay process |
| `market.market-data.sink.enabled` | boolean | `false` | Enable time-series capture |
| `market.market-data.sink.type` | `questdb` / `timescaledb` / `influxdb` | — | Required when `sink.enabled=true` |
| `market.market-data.sink.batch-size` | int | 1000 | Data points per batch flush |
| `market.market-data.sink.flush-interval-ms` | int | 1000 | Time-based flush interval (ms) |
| `market.market-data.sink.queue-capacity` | int (power-of-two) | 65536 | SPSC queue capacity between market-data thread and sink thread |
| `market.market-data.sink.retention-days` | int (≥ 0) | 7 | Time-series retention; 0 = unlimited |
| `market.market-data.sink.questdb.host` | string | localhost | QuestDB host |
| `market.market-data.sink.questdb.ilp-port` | int | 9009 | QuestDB ILP port |
| `market.market-data.sink.timescaledb.jdbc-url` | string | — | TimescaleDB JDBC URL |
| `market.market-data.sink.timescaledb.username` | string | — | |
| `market.market-data.sink.timescaledb.password` | string | — | |
| `market.market-data.sink.timescaledb.chunk-interval` | string | `1h` | Hypertable chunk interval |
| `market.market-data.sink.influxdb.url` | string | — | InfluxDB v2 base URL |
| `market.market-data.sink.influxdb.token` | string | — | Auth token |
| `market.market-data.sink.influxdb.org` | string | — | Organisation |
| `market.market-data.sink.influxdb.bucket` | string | — | Bucket |

**Valid enum values for `market.market-data.fields`:** `DEPTH`, `ORDER_COUNT`, `LAST_TRADE`, `TRADING_STATUS`, `SESSION_STATS`

---

## Error Handling

| Condition | Location | Behaviour |
|-----------|----------|-----------|
| Pool exhausted (matching thread) | `InstrumentProcessor` | Drop `BookChanged` event; increment `market.data.book_changed.dropped` Agrona counter; log rate-limited WARN (≤ once/second per instrument); `DepthCacheStore` not updated for dropped event |
| `BookChanged` queue full (matching thread) | `InstrumentProcessor` | Return claimed buffer to pool; increment dropped counter; same WARN as above |
| Unknown symbol in `MarketDataRequest` | `MarketDataAcceptor` | Send `MarketDataRequestReject` (Y), `MDReqRejReason=0` for that symbol; continue processing other symbols in the request |
| `max-subscriptions-per-session` exceeded | `MarketDataAcceptor` | `MarketDataRequestReject` (Y), `MDReqRejReason=2`, `Text="Subscription limit exceeded"`; existing subscriptions unaffected |
| `max-symbols-per-request` exceeded | `MarketDataAcceptor` | `MarketDataRequestReject` (Y), `MDReqRejReason=2`, `Text="Too many symbols in request"`; no subscriptions created from that request |
| Subscriber socket not writable (`EAGAIN`) | `IoThread` | Leave `pendingSlot` populated; retry on next cycle; newer snapshot from next dispatch overwrites slot (coalescing); increment `market.data.subscriber.coalesced` |
| Sink SPSC queue full | `BookChangeConsumer` | Drop `MarketDataPoint`; increment `market.data.sink.dropped` counter; market-data thread never blocks |
| Sink write failure | `SinkThread` | Log ERROR; continue; no impact on snapshot delivery |
| Relay not yet ready (`MarketDataRequest` received before `DUMP_END`) | Relay `MarketDataAcceptor` | Enqueue in pre-ready queue (capacity `relay.pre-ready-queue-capacity`); if queue full: `MarketDataRequestReject` (Y), `MDReqRejReason=2`, `Text="Relay not ready — queue full"` |
| Relay receives unknown frame type byte | Relay consumer | Log WARN; skip frame; increment error counter |
| Relay connects to non-primary upstream | Relay startup | Log FATAL and exit |
| I/O thread crash (uncaught exception) | `IoThread` | Log FATAL; send FIX `Logout` to all subscribers on that thread; increment `market.data.io.thread.crashes` counter; remaining threads continue unaffected |
| Subscription to HALTED instrument | `MarketDataAcceptor` | Accepted; current (frozen) `DepthCacheStore` snapshot sent immediately; further snapshots delivered when book or phase-change events occur |
| `TRADING_STATUS` omitted from field config | `MarketConfigValidator` at startup | Emit WARN (not FATAL); process starts normally |

---

## Acceptance Criteria Mapping

| AC | How Satisfied |
|----|--------------|
| AC-MD-01 | `MarketDataFIXAcceptor.fromApp()` dispatches `35=V` to `handleMarketDataRequest()`. For `SubscriptionRequestType=1` it calls `resolveInstrumentId(symbol)`, records the subscription in `activeSubscriptions` (via `SubscriptionRegistry.add` in the registry-backed flow) and immediately invokes `sendSnapshot(sessionId, symbol, depth)` from the current `DepthCacheEntry`; if the entry is empty, `sendEmptySnapshot()` is called instead |
| AC-MD-02 | `BookChangeConsumer.drainBookChangedEvents()` → `IoDispatcher.dispatch()` → `IoThread` write cycle delivers to all subscribers |
| AC-MD-03 | `MarketDataFIXAcceptor.handleMarketDataRequest()` calls `resolveInstrumentId(symbol)`; if it returns `-1` (no `DepthCacheStore` entry whose `symbol()` matches), `sendRequestReject(sessionId, mdReqId, "Unknown symbol: …")` builds a `MarketDataRequestReject` (35=Y) with `MDReqRejReason=0` (UNKNOWN_SYMBOL) and an explanatory `Text`; no entry is added to `activeSubscriptions` or `symbolToInstrument` |
| AC-MD-04 | `DepthWriter.write()` iterates `DepthCacheEntry` arrays up to `bidCount`/`askCount` (≤ `depth`); bids descending, asks ascending |
| AC-MD-05 | `InstrumentProcessor`: if `pool.poll()` returns null, increment `market.data.book_changed.dropped`, no exception, continue; next successful event updates `DepthCacheStore` and delivers normally |
| AC-MD-06 | `MarketDataFIXAcceptor.handleMarketDataRequest()` with `SubscriptionRequestType=2` (`DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST`) removes the `sessionId:symbol` entry from `activeSubscriptions`; the snapshot delivery loop iterates `activeSubscriptions` and therefore performs no further dispatch for the removed pair (`SubscriptionRegistry.remove` in the registry-backed flow) |
| AC-MD-07 | `MarketDataAcceptor.onLogout()` calls `registry.removeSession()`; all pending slots cleared by `IoThread` on next cycle; no further dispatch |
| AC-MD-08 | Reconnect and re-subscribe follows same path as AC-MD-01; `DepthCacheStore` always current |
| AC-MD-09 | `BookChangeConsumer.encodeAndDispatch()` returns early if `leaseHolder.isHeld()` is false |
| AC-MD-10 | Pool model (not single-slot) preserves every `BookChanged` in FIFO order; two consecutive changes enqueue two distinct buffers; both processed and dispatched separately |
| AC-MD-11 | `SnapshotEncoder.encode()` writes into single `encodeBuffer`; `IoDispatcher.dispatch()` copies same bytes into each subscriber slot via `System.arraycopy` |
| AC-MD-12 | `SubscriptionRegistry.subscribe()` iterates `IoThread` array for thread with min `subscriberCount`; tie-break: lowest index; counter incremented |
| AC-MD-13 | `IoThread.setPending()`: if `slot.dirty`, increment `market.data.subscriber.coalesced`; overwrite slot bytes; `slot.dirty = true` |
| AC-MD-14 | Subscriber always reads from its pending slot (latest overwritten bytes); no intermediate snapshots retained |
| AC-MD-15 | Each `IoThread` owns a disjoint subscriber partition; no inter-thread blocking |
| AC-MD-16 | `IoThread.writeAllPending()` uses rotating `writeStartOffset` |
| AC-MD-17 | Primary `BookChangeConsumer` calls `relayPublisher.publish()` after encode; one `SNAPSHOT` frame per book change |
| AC-MD-18 | Relay process `RelayConsumer` directly dispatches encoded bytes to its `IoThread` pending slots; no `DepthCacheStore` update for `SNAPSHOT` frames (only `DUMP_ENTRY` frames update local cache) |
| AC-MD-19 | Relay `MarketDataAcceptor`: if not ready, enqueue to `MpscArrayQueue` (pre-allocated, fixed capacity); on `DUMP_END`, atomically swap DepthCache, transition to ready, drain queue |
| AC-MD-47 | `DumpBroadcaster.broadcast()` called from `BookChangeConsumer` event loop at configured interval; writes `DUMP_BEGIN` + N × `DUMP_ENTRY` + `DUMP_END` to `RelayChannel` |
| AC-MD-48 | Relay `RelayConsumer`: on `SNAPSHOT` frame, update local DepthCache entry |
| AC-MD-49 | `RelayChannel` implementations frame with one-byte type prefix; relay consumer checks prefix; unknown prefix → WARN + skip |
| AC-MD-20 | Relay failure → subscribers disconnect; reconnect to another relay; re-subscribe → immediate snapshot from relay's local DepthCache |
| AC-MD-21 | `relay.enabled=false`: `RelayChannel` bean not created; `RelayPublisher` and `DumpBroadcaster` not constructed |
| AC-MD-22–26 | `FieldGroup` config drives `SnapshotEncoder` constructor; `DepthWriter` always first; optional writers added conditionally; no branching in `encode()` hot path |
| AC-MD-27 | `BookChangeConsumer.drainFillEvents()`: fill event → `entry.updateFromFill()` → re-encode and dispatch (LAST_TRADE path) |
| AC-MD-28 | `BookChangeConsumer.drainPhaseChangeEvents()`: phase event → `entry.updateTradingStatus()` → re-encode and dispatch (TRADING_STATUS path) |
| AC-MD-29 | Fill event queue and phase-change queue are only created when at least one dependent field group is enabled |
| AC-MD-30–35 | `SessionStatsWriter` appends statistics entries; `DepthCacheEntry.resetSessionStats()` called on appropriate phase transitions; zero-price entries omitted |
| AC-MD-36–46 | `SinkThread` / `BatchingTimeSeriesSink` / `SpscArrayQueue` pipeline; `@ConditionalOnProperty` sink auto-configurations; `SinkThread` not created when `sink.enabled=false` |
| AC-MD-50 | `MarketDataAcceptor`: per-session active subscription count check before adding; `MarketDataRequestReject` (Y) if exceeded |
| AC-MD-51 | `MarketDataAcceptor`: `NoRelatedSym` count check before any subscriptions from request; `MarketDataRequestReject` (Y) if exceeded |
| AC-MD-52–53 | Subscription to HALTED instrument: `DepthCacheEntry` holds frozen state; `snapshotPublisher.publishSnapshot()` sends immediately; `tradingStatus` included if `TRADING_STATUS` enabled |
| AC-MD-54 | Pool exhaustion: `DepthCacheStore` not updated; subscriber re-subscribing during exhaustion window gets pre-exhaustion snapshot; `market.data.book_changed.dropped` incremented |
| AC-MD-55–56 | `MarketConfigValidator` checks for `TRADING_STATUS` in configured fields; emits WARN if absent; no FATAL |
| AC-MD-57 | `IoThread.run()` catch block on `Throwable`: log FATAL; send FIX `Logout` to partition subscribers; increment `market.data.io.thread.crashes`; exit thread |
| AC-MD-58 | `MarketDataFIXAcceptor.handleMarketDataRequest()` keys `activeSubscriptions` and `symbolToInstrument` by `sessionId:symbol`, so two subscribes from the same session for distinct symbols (e.g. AAPL and MSFT) produce two distinct entries; the snapshot delivery loop iterates `activeSubscriptions` and resolves each entry's symbol independently via `symbolToInstrument` → `DepthCacheStore.get`. Per-instrument `OrderBook` isolation is *not* satisfied in single-shard topologies because the matching layer collapses all instruments on a shard into one `InstrumentProcessor`; the AC scope is limited to `MarketDataFIXAcceptor` routing |
| AC-MD-59 | `MarketDataFIXAcceptor.handleMarketDataRequest()` calls `sendEmptySnapshot()` when `DepthCacheStore.get(instrumentId)` returns a registered entry whose `bidCount`/`askCount` are zero (or null); `sendEmptySnapshot()` writes a `MarketDataSnapshotFullRefresh` (35=W) with `Symbol`, `MDReqID="SRV"`, and `NoMDEntries=0` |
| AC-MD-60 | `OrderBook.depthSnapshot(int, long[], long[])` walks each price-level deque (`SortedLongKeyMap` value), summing `displayQty()` (or `quantity()` when display=0) across every `OrderEntry` in the deque, and writes one aggregated `(price, qty)` pair per level into the supplied output arrays. `InstrumentProcessor.emitBookChangedIfNeeded()` invokes this for each side, so the resulting `BookChangedBuffer` (and hence the snapshot delivered to subscribers) carries one entry per price level regardless of how many orders rest at that price |

---

## Concurrency Notes

### Thread Ownership (market-data layer)

| Mutable State | Owner Thread | Access Pattern | Locking |
|--------------|-------------|----------------|---------|
| `DepthCacheStore` (`Int2ObjectHashMap<DepthCacheEntry>`) | `md-consumer` (T6) | Single-writer, single-reader | None |
| `SubscriptionRegistry` mutations | `md-consumer` (T6) (enqueued from QFJ threads, processed in event loop) | Single-writer within loop | None |
| `SubscriptionRegistry` reads (`subscribersFor()`) | `md-consumer` (T6) | Same thread as mutations | None |
| `SnapshotEncoder.encodeBuffer` | `md-consumer` (T6) | Single thread | None |
| `IoThread.pendingSlots` | Written by `md-consumer` (T6) via `setPending()`; read by `md-io-{N}` (T18+) after volatile signal | Producer/consumer via volatile signal | Volatile (no lock) |
| `IoThread.writeStartOffset` | `md-io-{N}` exclusively | Single-writer | None |
| Sink SPSC queue | Written by `md-consumer` (T6); read by `sink-thread` (T17) | SPSC | None (lock-free) |
| `BookChangedBufferPool` pool queue | Written by `md-consumer` (T6); read by `matching-{N}` (T5) | SPSC | None |
| `BookChangedBufferPool` bookChangedQueue | Written by `matching-{N}` (T5); read by `md-consumer` (T6) | SPSC (Topology A); Chronicle Queue (Topology B) | None |

### Cross-Thread Visibility: IoDispatcher → IoThread

The slot-write → signal → slot-read chain establishes happens-before via the Java Memory Model:
1. `md-consumer` writes slot bytes via `System.arraycopy` (plain writes into `IoThread`-owned arrays)
2. `md-consumer` writes signal via `AtomicInteger.set()` (volatile write)
3. `md-io-{N}` reads signal via `AtomicInteger.get()` (volatile read)
4. `md-io-{N}` reads slot bytes (all prior writes visible per JMM happens-before chain)

An `IoThread` must always perform the volatile `signal.get()` read before reading any pending slot. A plain (non-volatile) signal write would break this guarantee.

### Fill Event Queue Type Selection

The fill event queue injected into `BookChangeConsumer` is:
- `SpscArrayQueue<FillEvent>` when only CLOB fills are active (no RFQ)
- `MpscArrayQueue<FillEvent>` when both `InstrumentProcessor` (CLOB) and `RfqTradeReporter` (RFQ) are producers simultaneously

`market-app` selects the queue type at wiring time based on `market.rfq.enabled`. `BookChangeConsumer` accepts a `MessagePassingQueue<FillEvent>` reference, which is the common supertype of both JCTools types.

### Allocation-Free Constraints

The `BookChanged` publish path (matching thread side) is allocation-free:
- `DirectBuffer` claimed from pre-allocated pool (no `new`)
- Depth snapshot written via `buffer.putLong()` / `buffer.putInt()` calls (no object creation)
- Buffer reference enqueued via `SpscArrayQueue.offer()` (stores reference, no copy)

`BookChangeConsumer` (market-data thread T6) is not required to be allocation-free — it is off the critical path. However, allocation within the encode path should be minimised to reduce GC pressure. `DepthCacheEntry` arrays are pre-allocated; `SnapshotEncoder.encodeBuffer` is pre-allocated. The `List<FieldWriter>` iteration does not allocate (no enhanced-for iterator on `ArrayList` due to index-based loop or stored reference). `IoDispatcher.dispatch()` uses `System.arraycopy` into pre-allocated pending slot arrays.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| 001 — CLOB Matching Engine | `InstrumentProcessor` and `ClobMatchingEngine` are modified to publish `BookChanged` events and `FillEvent`s. The `SortedLongKeyMap` traversal for depth snapshot is implemented here. `PriceLevelEntry` extended if `ORDER_COUNT` is enabled. |
| 005 — FIX Session | Market data acceptor uses a separate QFJ acceptor config on port `market.market-data.port`. Cross-port message validation: order-entry messages received on port B are rejected with `BusinessMessageReject (35=j)`, and market-data messages received on port A are similarly rejected. |
| 008 — Cancel-on-Disconnect | `CancelAll` coalescing: `InstrumentProcessor` suppresses individual `BookChanged` events during a `CancelAll` and emits a single coalesced event per instrument after all cancels complete. This is coordinated by the `inCancelAll` flag tracked per instrument in `InstrumentProcessor`. |
| 009 — Persistence | In Topology B, `BookChangedLogWriter` appends `BookChanged` events to a Chronicle Queue log; `BookChangeConsumer` tails this log via `BookChangedLogTransport`. In Topology A, `BookChangeConsumer` reads directly from an in-memory `SpscArrayQueue`. |
| 010 — Observability | Agrona counter slots (`market.data.book_changed.dropped`, `market.data.snapshot.encoded`, `market.data.subscriber.coalesced`, etc.) allocated in `MetricsConfiguration`; bridged to Micrometer by `MetricsReporter` in `market-app`. |
| 011 — RFQ Engine | `RfqTradeReporter` publishes `FillEvent`s to the fill event queue consumed by `BookChangeConsumer` when `LAST_TRADE` or `SESSION_STATS` is enabled. The `FillEvent` queue type becomes `MpscArrayQueue` when RFQ is enabled. |
| 013 — Market Data HA | `MarketDataLeaseHolder` wraps the `LeaseManager` interface (etcd in Topology B/C). `BookChangeConsumer` and `SnapshotPublisher` check `isHeld()` before publishing. Relay architecture shares the same lease design. |
| 016 — Market Phases / Auctions | `InstrumentStateStore` publishes `PhaseChangeEvent`s consumed by `BookChangeConsumer` for `TRADING_STATUS` updates and `SESSION_STATS` session-reset logic. |
| 026 — Incremental Market Data | The pool-based `BookChanged` ownership model (FIFO order preserved) is a prerequisite. `BookChangeConsumer` will be extended with a delta-computation step; no structural change to the pool or buffer protocol is required. |
