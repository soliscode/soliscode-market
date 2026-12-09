# market-marketdata Module Design

> Java design for the `market-marketdata` module -- market data broadcast layer. Consumes `BookChanged` events from the matching layer, maintains a per-instrument `DepthCache`, encodes `MarketDataSnapshotFullRefresh` (MsgType=W) once per book change, and fans out pre-encoded snapshots to FIX subscribers on a dedicated port. Optionally captures snapshots to a time-series database via a pluggable `TimeSeriesSink` interface.

**Package:** `com.soliscode.market.marketdata`

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| Annotation-free | No Spring, no QuickFIX/J, no SBE annotations. All framework wiring happens in `market-app`. |
| Depends only on `market-api` | Compile-time dependency on `market-api` only. QuickFIX/J, Chronicle Queue, and Aeron are runtime dependencies injected by `market-app`. |
| No matching-layer knowledge | The module never inspects order state, matching logic, or sequencer internals. It consumes `BookChanged` events as opaque depth snapshots. |
| No transport/codec dependency | Transport implementations (`BookChangedLogTransport`, `InProcessTransport`) are injected at startup. The module programs against the `BookChanged` interface from `market-api`. |
| Off-critical-path only | Market data processing must never block or slow the matching hot path. All interactions with the matching layer are via non-blocking queues with drop-on-full semantics. |

---

## 2. Package Structure

```
com.soliscode.market.marketdata/
    BookChangeConsumer.java
    DepthCacheEntry.java
    DepthCacheStore.java
    SubscriptionRegistry.java
    SnapshotEncoder.java
    SnapshotPublisher.java
    MarketDataAcceptor.java
    MarketDataLeaseHolder.java
    MarketDataStandbyLagMonitor.java
    MarketDataHandoffGate.java
    BookChangedStreamPositionProvider.java
    IoDispatcher.java
    IoThread.java
    FieldWriter.java
    DepthWriter.java
    OrderCountWriter.java
    LastTradeWriter.java
    TradingStatusWriter.java
    SessionStatsWriter.java
    FieldGroup.java
    TimeSeriesSink.java
    MarketDataPoint.java
    BatchingTimeSeriesSink.java
    SinkThread.java
    RelayChannel.java
    RelayPublisher.java
```

---

## 3. Class Inventory

| Class / Interface | Responsibility |
|-------------------|---------------|
| `BookChangeConsumer` | Single-threaded event loop. Drains `BookChanged` buffers from the matching layer (via injected queue or transport). Updates `DepthCacheStore`. Triggers `SnapshotEncoder` and `IoDispatcher`. Releases buffers back to the pool. Active in both primary and standby roles. Also drains fill-event and phase-change SPSC queues when `LAST_TRADE`, `SESSION_STATS`, or `TRADING_STATUS` field groups are enabled. |
| `DepthCacheEntry` | Per-instrument depth state: pre-allocated `long[]` arrays for bid/ask prices and quantities (length = `depth`), `int bidCount`, `int askCount`. Optionally holds `int[] bidOrderCounts`, `int[] askOrderCounts` (when `ORDER_COUNT` enabled), `long lastPx`, `long lastQty` (when `LAST_TRADE` enabled), `int tradingStatus` (when `TRADING_STATUS` enabled), and session statistics fields (`highPx`, `lowPx`, `openPx`, `closePx`, `totalVolume`) when `SESSION_STATS` enabled. |
| `DepthCacheStore` | `Int2ObjectHashMap<DepthCacheEntry>` (Agrona) keyed on `instrumentId` (int32). Initialised at startup with one entry per configured instrument. Accessed only by the single `BookChangeConsumer` thread -- no synchronisation. The injectable bean exposed to `market-app` is `DepthCacheStore` (not `DepthCacheEntry`). See Design Note 11.8 for naming clarification. |
| `SubscriptionRegistry` | Tracks `(sessionId, instrumentId)` subscription pairs. Primary index: `Map<Integer, List<SubscriberHandle>>` keyed on `instrumentId` (hot-path optimised). Secondary index: `Map<Integer, Set<Integer>>` keyed on `sessionId` (for disconnect cleanup). Assigns each subscriber to an I/O thread partition by round-robin. |
| `SnapshotEncoder` | Encodes the FIX body of `MarketDataSnapshotFullRefresh` (MsgType=W) once per book change using a composed writer chain assembled at startup from `market.market-data.fields`. Writes into a pre-allocated per-instrument `byte[]` encode buffer. No per-message branching. |
| `SnapshotPublisher` | Sends `MarketDataSnapshotFullRefresh` to individual subscribers. Used for initial subscription snapshots (from `DepthCacheStore`) and on-demand snapshots. Checks `isHeld()` before each write in Topology B/C. |
| `MarketDataAcceptor` | QuickFIX/J `Application` implementation for the market data FIX acceptor on port `market.market-data.port`. Handles `MarketDataRequest` (V) subscribe/unsubscribe. Delegates to `SubscriptionRegistry` and `SnapshotPublisher`. Started only when the lease is held (Topology B/C). |
| `MarketDataLeaseHolder` | Wraps `LeaseManager` (from `market-api`) with lease key `market/market-data/lease`. Heartbeats on a background thread. Exposes `isHeld()` and `currentFencingToken()` to gate acceptor startup and snapshot publishing. In Topology A, uses `InMemoryLeaseManager` (always held). |
| `IoDispatcher` | Distributes pre-encoded snapshot body bytes to I/O threads. For each book change, copies encoded bytes into the pending slot of every subscribed subscriber, then signals the owning I/O threads. |
| `IoThread` | One of `market.market-data.io-threads` threads. Owns a disjoint partition of subscribers. Runs a busy-spin or park/unpark loop. On signal, iterates its partition and performs non-blocking socket writes of FIX-framed snapshots. Handles per-subscriber coalescing: if a pending slot is unwritten when a new snapshot arrives, the new snapshot overwrites the old one. Rotates write order per cycle for fairness. |
| `FieldWriter` | Functional interface: `int write(byte[] buffer, int offset, DepthCacheEntry entry)`. Each implementation appends FIX tag-value pairs for its field group. |
| `DepthWriter` | `FieldWriter` implementation. Writes `Symbol` (55), `NoMDEntries` (268), and bid/ask entries with `MDEntryType` (269), `MDEntryPx` (270), `MDEntrySize` (271). Always present in the composed writer chain. |
| `OrderCountWriter` | `FieldWriter` implementation. Appends `NumberOfOrders` (346) to each depth entry. Active when `ORDER_COUNT` is in `market.market-data.fields`. |
| `LastTradeWriter` | `FieldWriter` implementation. Appends an `MDEntryType=2` (Trade) entry with last trade price and quantity. Active when `LAST_TRADE` is in `market.market-data.fields`. Omitted if no trade has occurred. |
| `TradingStatusWriter` | `FieldWriter` implementation. Writes `SecurityTradingStatus` (326) as a top-level field. Active when `TRADING_STATUS` is in `market.market-data.fields`. |
| `SessionStatsWriter` | `FieldWriter` implementation. Appends `MDEntryType=7` (High), `8` (Low), `4` (Opening), `5` (Closing), `B` (TradeVolume) entries. Active when `SESSION_STATS` is in `market.market-data.fields`. Entries with zero price are omitted. |
| `FieldGroup` | Enum: `DEPTH`, `ORDER_COUNT`, `LAST_TRADE`, `TRADING_STATUS`, `SESSION_STATS`. |
| `TimeSeriesSink` | Interface: `write(MarketDataPoint)` / `writeBatch(List<MarketDataPoint>)` / `flush()` / `close()`. Defined in this module. Implemented by optional `market-sink-*` modules. |
| `MarketDataPoint` | Record: `long instrumentId`, `long timestampNanos`, depth arrays, and optional field-group fields. Carries all data needed for a single time-series write. |
| `BatchingTimeSeriesSink` | Wraps any `TimeSeriesSink`. Accumulates `MarketDataPoint` instances in a buffer. Flushes on count threshold (`batch-size`) or time threshold (`flush-interval-ms`). Runs on the sink thread. |
| `SinkThread` | Dedicated thread draining the SPSC queue between the market-data thread and `BatchingTimeSeriesSink`. Delegates batch writes to the wrapped sink. |
| `MarketDataStandbyLagMonitor` | Runs within the `BookChangeConsumer` event loop (called at ~1-second intervals via `checkLag()`). Computes the lag between the `BookChanged` stream's current tail position (`BookChangedStreamPositionProvider.tailPosition()`) and the standby's last-applied event position (`BookChangeConsumer.lastAppliedPosition()`). Emits a WARN log and increments the `marketdata.ha.standby.lag.events` Agrona counter when lag exceeds `market.market-data.ha.standby-lag-alert-threshold`. Exposes `currentLag()` (volatile read, no side effects) for `MarketDataHandoffGate`. Active in both primary and standby roles; primary uses it to confirm its own reader is keeping up. |
| `MarketDataHandoffGate` | Validates preconditions for a planned handoff and executes the primary-side handoff sequence. Called from the admin API request thread (Feature 021). Steps: (1) check `lagMonitor.currentLag() <= handoffMaxLagEvents`; (2) call `IoDispatcher.awaitDrained()`; (3) call `MarketDataAcceptor.sendLogoutToAllSessions()`; (4) call `MarketDataAcceptor.awaitAllSessionsClosed(timeoutMs)`; (5) call `MarketDataLeaseHolder.release()`. Returns `HandoffResult` enum (`OK`, `LAG_TOO_HIGH`, `NOT_PRIMARY`). |
| `BookChangedStreamPositionProvider` | Package-private interface: `long tailPosition()`. Topology B implementation wraps `ChronicleQueue.lastIndex()`. Topology C implementation reads an Aeron `Publication.position()` counter from the matching layer's admin endpoint. Injected by `market-app`. |
| `RelayChannel` | Abstraction for the internal channel between primary and relay processes. Implementations: Chronicle Queue (Topology B, co-located), Aeron MDC (Topology C, cross-host; same MediaDriver as the `BookChangedLogTransport` Aeron stream). Both carry the same frame format: `[frameType: int8] [instrumentId: int32] [seq: int64] [bodyLength: int32] [body: byte[]]`. Aeron gives one-publication fan-out to N relay subscribers without a per-client write loop on the primary; Aeron Archive provides the same persistence/replay story Chronicle Queue provides on the B side. Plain TCP is explicitly not supported — consistent transport with the matching→market-data stream keeps one operational moving part instead of two. |
| `RelayPublisher` | Used by the primary process to write pre-encoded snapshot bodies to the `RelayChannel`. One write per book change regardless of relay count. |

### RFQ trade prints, as built (T-0307, ADR 049 §5, §8)

| Class / Interface | Responsibility |
|-------------------|---------------|
| `RfqTradePrintChannel` | Implements `market-api` `RfqTradePrintSink`. A pre-allocated single-producer / single-consumer ring of primitive slots (instrument, trade id, price, quantity, aggressor side, time) from the RFQ engine thread to the `md-event-pump` thread. Capacity a power of two (`market-app` sizes it from `market.market-data.rfq-fill-queue-capacity`, 1,024 when unset). A full ring drops and counts (`dropped()`), WARN at most once a second. |
| `MdEventPump` | `setRfqTradePrints(channel)`: drains the channel each iteration after its event channel, calling `MatchingEventBroker.onRfqTrade`; a listener failure loses that print only. |
| `MatchingEventBroker` | `onRfqTrade` fans out to the listeners, in registration order, through `MatchingEventListener.onRfqTrade` (default no-op); it never reaches `onTrade`. |
| `MdFixAcceptorBridge` | `onRfqTrade`: keeps the trade as the instrument's last for snapshots, with its mark, and dispatches a trade print (`bookChangeFollows` false, so full-refresh subscribers get a snapshot). `setRfqTradeMark(tag, value)` (tags 275, 625, 277, or 0 for none; value printable ASCII without spaces, not empty) is called by `market-app` from `market.market-data.rfq-trade-mark.*`. |
| `TradePrintEvent`, `SnapshotEvent` (`market-api`, `fixmd.spi.events`) | Gain `markTag()` / `markValue()` and `lastTradeMarkTag()` / `lastTradeMarkValue()` (defaults `0` / empty). The `fix44standard` and `fix50sp2standard` plugins (`AbstractStandardMdFormatPlugin`) write `<tag>=<value>` after 271. There is no separate `rfq` flag: a mark tag of 0 is an unmarked print. |
| `MdSbeEventDispatcher`, `MdSbeTrade`, `SbeDefaultPlugin` | An RFQ trade becomes a `TradeReport` with `mechanism` RFQ (`md-sbe-v1.xml` schema version 3, field appended). |
| `RelayMatchingEventPublisher`, `MatchingEventCodec` (in `market-api` since T-0524) | The primary publishes an RFQ trade, while it holds the lease, as sub-type `0x06` (the `Trade` body). The relay decodes it into `onRfqTrade`; a relay of the previous release throws on the unknown sub-type and `RelayMatchingEventConsumer` logs it at WARN. |

The depth cache is not updated by RFQ trades (nor, on this path, by order-book trades).

**From RFQ's output (T-0617, ADR 067 §3).** On RFQ's cluster the producer of the ring is no longer the engine or
the gateway's copier but a reader of RFQ's output, which prints each trade once, from its requester's
`TRADE_EXECUTED` leg, and never while it catches up: the gateway's response poller's reader (`market-app`
`RfqOutputEvents`) where the gateway runs a market-data pump (Topology B's relays receive the prints through
`RelayMatchingEventPublisher`, as before), and in an orchestrated `market-data-primary` `MarketDataRfqPrints`
(`market-app`), whose reader hands each print through an `RfqTradePrintChannel` that the cluster market-data feed
drains on its own thread, setting the record context (`ClusterFeedSequence`) to `(15, 0)` before each print; that
reader waits for room rather than drop. Market data's readiness does not wait for RFQ's reader. The SBE line carries
no RFQ print in an orchestrated deployment (its line channels are the matching shards'); FIX market data prints them.
Topology A keeps the engine's prints.

---

## 4. Interface Contracts

### 4.1 TimeSeriesSink

```java
/**
 * Pluggable sink for market data time-series capture.
 *
 * <p>Implementations live in optional {@code market-sink-*} modules.
 * Each implementation is loaded via Spring Boot auto-configuration
 * ({@code @ConditionalOnProperty}). Only the module on the classpath
 * is instantiated.</p>
 *
 * <p>Thread safety: all methods are called from the single {@code SinkThread}.
 * Implementations do not need to be thread-safe.</p>
 */
public interface TimeSeriesSink {

    /**
     * Writes a single data point to the time-series store.
     *
     * @param point the market data snapshot to persist
     */
    void write(MarketDataPoint point);

    /**
     * Writes a batch of data points to the time-series store.
     *
     * <p>Preferred over repeated {@code write()} calls. Implementations
     * should use batch-insert or batch-write APIs for efficiency.</p>
     *
     * @param points the batch of data points; never null or empty
     */
    void writeBatch(java.util.List<MarketDataPoint> points);

    /**
     * Flushes any buffered writes to the underlying store.
     *
     * <p>Called by {@code BatchingTimeSeriesSink} on time-based flush
     * or on shutdown.</p>
     */
    void flush();

    /**
     * Releases resources (connections, buffers).
     *
     * <p>Called once on graceful shutdown. Idempotent.</p>
     */
    void close();
}
```

### 4.2 FieldWriter

```java
/**
 * Writes a subset of FIX tag-value pairs for a single field group
 * into the encode buffer.
 *
 * <p>Implementations are stateless. The composed writer chain is
 * assembled once at startup and invoked on every encode call.</p>
 */
@FunctionalInterface
public interface FieldWriter {

    /**
     * Appends FIX tag-value pairs for this field group.
     *
     * @param buffer the target byte array (pre-allocated)
     * @param offset the current write position within the buffer
     * @param entry  the DepthCacheEntry to read field values from
     * @return the new write position (offset + bytes written)
     */
    int write(byte[] buffer, int offset, DepthCacheEntry entry);
}
```

### 4.3 RelayChannel

```java
/**
 * Internal channel between primary market-data process and relay processes.
 *
 * <p>Two implementations: {@code ChronicleRelayChannel} (Topology B,
 * co-located shared memory via SingleChronicleQueue) and
 * {@code AeronRelayChannel} (Topology C, cross-host via Aeron MDC on the
 * same MediaDriver that carries the matching → market-data BookChanged
 * stream). Both carry the same 17-byte frame header:
 * {@code [frameType: int8] [instrumentId: int32] [seq: int64] [bodyLength: int32] [body: byte[]]}.</p>
 *
 * <p>Frame types are defined by {@link RelayFrameType}:
 * {@code SNAPSHOT (0x01)}, {@code DUMP_BEGIN (0x02)}, {@code DUMP_ENTRY (0x03)},
 * {@code DUMP_END (0x04)}, {@code DELTA (0x05)}.</p>
 */
public interface RelayChannel {

    /**
     * Publishes one pre-encoded frame to all relay consumers. The body is
     * the frame payload only; the 17-byte header is prepended by the
     * implementation in a single write (one Chronicle excerpt or one
     * Aeron offer).
     *
     * @param frameType    frame type discriminator (see {@link RelayFrameType})
     * @param instrumentId the instrument identity
     * @param seq          monotonic per-instrument sequence number
     * @param body         the pre-encoded frame body bytes
     * @param offset       start offset within the body array
     * @param length       number of body bytes
     * @return true if published; false if channel is full or disconnected
     */
    boolean publishFrame(byte frameType, int instrumentId, long seq,
                         byte[] body, int offset, int length);

    /**
     * Polls for the next available frame from the primary. Used by relay
     * processes. Reads one excerpt / one image fragment, deframes, and
     * invokes the handler inline. Must be called from a single thread.
     *
     * @param handler callback invoked with (frameType, instrumentId, seq, body, offset, length)
     * @return true if a frame was consumed; false if empty
     */
    boolean pollFrame(RelayFrameHandler handler);

    void close();
}

@FunctionalInterface
public interface RelayFrameHandler {
    void onFrame(byte frameType, int instrumentId, long seq,
                 byte[] body, int offset, int length);
}
```

---

## 5. Class Details

### 5.1 BookChangeConsumer

The central event loop of the market-data module. Runs on a single dedicated thread.

```java
public class BookChangeConsumer {

    private final DepthCacheStore depthCacheStore;
    private final SnapshotEncoder snapshotEncoder;
    private final IoDispatcher ioDispatcher;
    private final SnapshotPublisher snapshotPublisher;
    private final MarketDataLeaseHolder leaseHolder;

    // Injected event sources (topology-dependent)
    private final java.util.function.Supplier<BookChanged> bookChangedSource;
    private final java.util.function.Consumer<Object> bufferReleaser;

    // Optional event queues (created only when field groups require them)
    // FillEvent is com.soliscode.market.api.FillEvent -- defined in market-api because both
    // market-matching (CLOB fills via InstrumentProcessor) and market-rfq (RFQ fills via
    // RfqTradeReporter) produce these events. market-app wires both fill event sources into
    // a single queue injected here: MpscArrayQueue when both CLOB and RFQ fills are possible,
    // SpscArrayQueue when only one source is active. BookChangeConsumer drains it regardless
    // of queue type through the same poll() interface.
    private final org.jctools.queues.MessagePassingQueue<com.soliscode.market.api.FillEvent> fillEventQueue; // null if LAST_TRADE and SESSION_STATS disabled
    private final org.jctools.queues.SpscArrayQueue<PhaseChangeEvent> phaseQueue;    // null if TRADING_STATUS and SESSION_STATS disabled

    // Optional sink queue
    private final org.jctools.queues.SpscArrayQueue<MarketDataPoint> sinkQueue;      // null if sink.enabled=false

    /**
     * Main event loop. Called repeatedly by the owning thread.
     *
     * <p>Processing order:</p>
     * <ol>
     *   <li>Drain fill events -> update DepthCacheEntry.lastPx/lastQty/session stats</li>
     *   <li>Drain phase-change events -> update DepthCacheEntry.tradingStatus, reset session stats</li>
     *   <li>Drain BookChanged buffers -> update depth arrays, encode, dispatch</li>
     * </ol>
     *
     * <p>Fill and phase-change events that update DepthCache fields trigger
     * a re-encode and dispatch only if a subscriber is subscribed to the
     * affected instrument.</p>
     */
    public int processEvents() {
        int processed = 0;
        processed += drainFillEvents();
        processed += drainPhaseChangeEvents();
        processed += drainBookChangedEvents();
        return processed;
    }

    private int drainBookChangedEvents() {
        int count = 0;
        BookChanged event;
        while ((event = bookChangedSource.get()) != null) {
            int instrumentId = event.instrumentId();
            DepthCacheEntry entry = depthCacheStore.get(instrumentId);
            updateDepthCache(entry, event);
            encodeAndDispatch(instrumentId, entry);
            offerToSink(instrumentId, entry);
            bufferReleaser.accept(event); // return buffer to pool
            count++;
        }
        return count;
    }

    private void encodeAndDispatch(int instrumentId, DepthCacheEntry entry) {
        if (!leaseHolder.isHeld()) {
            return; // standby role: suppress publishing
        }
        byte[] encoded = snapshotEncoder.encode(instrumentId, entry);
        int length = snapshotEncoder.lastEncodedLength();
        ioDispatcher.dispatch(instrumentId, encoded, length);
    }
}
```

**Threading:** Single-threaded. Accessed only by the market-data consumer thread. The `bookChangedSource` supplier abstracts the topology:
- Topology A: wraps an `SpscArrayQueue<BookChanged>` polled from the matching layer's off-path queue.
- Topology B: wraps a `BookChangedLogTransport` (Chronicle Queue tailer).
- Topology C: wraps an Aeron subscriber.

### 5.2 DepthCacheEntry

```java
/**
 * Pre-allocated depth state for a single instrument.
 *
 * <p>Arrays are sized to {@code depth} at construction. All updates
 * are in-place overwrites -- no allocation after startup.</p>
 *
 * <p>Thread safety: accessed only by the single BookChangeConsumer thread.</p>
 */
public class DepthCacheEntry {

    private final int depth;
    private final String symbol;

    // DEPTH (always present)
    private int bidCount;
    private int askCount;
    private final long[] bidPrices;
    private final long[] bidQtys;
    private final long[] askPrices;
    private final long[] askQtys;

    // ORDER_COUNT (optional)
    private final int[] bidOrderCounts;  // null if ORDER_COUNT disabled
    private final int[] askOrderCounts;  // null if ORDER_COUNT disabled

    // LAST_TRADE (optional)
    private long lastPx;
    private long lastQty;

    // TRADING_STATUS (optional)
    private int tradingStatus;

    // SESSION_STATS (optional)
    private long highPx;
    private long lowPx;
    private long openPx;
    private long closePx;
    private long totalVolume;

    public DepthCacheEntry(int depth, String symbol, java.util.Set<FieldGroup> enabledGroups) {
        this.depth = depth;
        this.symbol = symbol;
        this.bidPrices = new long[depth];
        this.bidQtys = new long[depth];
        this.askPrices = new long[depth];
        this.askQtys = new long[depth];
        this.bidOrderCounts = enabledGroups.contains(FieldGroup.ORDER_COUNT) ? new int[depth] : null;
        this.askOrderCounts = enabledGroups.contains(FieldGroup.ORDER_COUNT) ? new int[depth] : null;
    }

    /**
     * Overwrites depth arrays from a BookChanged event.
     * O(depth) copy -- no allocation.
     */
    public void updateFromBookChanged(BookChanged event) {
        this.bidCount = event.bidLevelCount();
        this.askCount = event.askLevelCount();
        for (int i = 0; i < bidCount; i++) {
            bidPrices[i] = event.bidPrice(i);
            bidQtys[i] = event.bidQuantity(i);
        }
        for (int i = 0; i < askCount; i++) {
            askPrices[i] = event.askPrice(i);
            askQtys[i] = event.askQuantity(i);
        }
    }

    /**
     * Updates session statistics from a fill event.
     */
    public void updateFromFill(long fillPrice, long fillQty) {
        this.lastPx = fillPrice;
        this.lastQty = fillQty;
        if (fillPrice > highPx) highPx = fillPrice;
        if (lowPx == 0 || fillPrice < lowPx) lowPx = fillPrice;
        if (openPx == 0) openPx = fillPrice;
        totalVolume += fillQty;
    }

    /**
     * Resets session statistics at the start of a new trading session.
     */
    public void resetSessionStats() {
        highPx = 0;
        lowPx = 0;
        openPx = 0;
        totalVolume = 0;
        // closePx carries over from previous session until explicitly set
    }

    // Accessors omitted for brevity.
}
```

### 5.3 DepthCacheStore

```java
/**
 * Container for all per-instrument DepthCacheEntry instances.
 *
 * <p>Backed by Agrona {@code Int2ObjectHashMap} for O(1) lookup
 * without boxing. Initialised at startup with one entry per
 * configured instrument.</p>
 */
public class DepthCacheStore {

    private final org.agrona.collections.Int2ObjectHashMap<DepthCacheEntry> entries;

    public DepthCacheStore(int instrumentCount) {
        this.entries = new org.agrona.collections.Int2ObjectHashMap<>(instrumentCount, 0.65f);
    }

    public void register(int instrumentId, DepthCacheEntry entry) {
        entries.put(instrumentId, entry);
    }

    public DepthCacheEntry get(int instrumentId) {
        return entries.get(instrumentId);
    }
}
```

### 5.4 SnapshotEncoder

```java
/**
 * Encodes the FIX body of MarketDataSnapshotFullRefresh (MsgType=W)
 * once per book change.
 *
 * <p>The composed writer chain is assembled at startup from
 * {@code market.market-data.fields}. Each invocation traverses
 * the chain with one indirect call per field group (~4-5 groups).
 * The overhead is negligible compared to price formatting.</p>
 *
 * <p>Thread safety: accessed only by the single BookChangeConsumer thread.</p>
 */
public class SnapshotEncoder {

    private final java.util.List<FieldWriter> writers;
    private final byte[] encodeBuffer;     // pre-allocated, reused per encode
    private int lastEncodedLength;

    public SnapshotEncoder(java.util.Set<FieldGroup> enabledGroups, int maxBufferSize) {
        this.writers = new java.util.ArrayList<>();
        this.writers.add(new DepthWriter());
        if (enabledGroups.contains(FieldGroup.ORDER_COUNT)) {
            this.writers.add(new OrderCountWriter());
        }
        if (enabledGroups.contains(FieldGroup.LAST_TRADE)) {
            this.writers.add(new LastTradeWriter());
        }
        if (enabledGroups.contains(FieldGroup.TRADING_STATUS)) {
            this.writers.add(new TradingStatusWriter());
        }
        if (enabledGroups.contains(FieldGroup.SESSION_STATS)) {
            this.writers.add(new SessionStatsWriter());
        }
        this.encodeBuffer = new byte[maxBufferSize];
    }

    /**
     * Encodes the snapshot body for the given instrument.
     *
     * @return the encode buffer (caller must use {@link #lastEncodedLength()}
     *         to determine valid bytes)
     */
    public byte[] encode(int instrumentId, DepthCacheEntry entry) {
        int offset = 0;
        for (FieldWriter writer : writers) {
            offset = writer.write(encodeBuffer, offset, entry);
        }
        lastEncodedLength = offset;
        return encodeBuffer;
    }

    public int lastEncodedLength() {
        return lastEncodedLength;
    }
}
```

### 5.5 SubscriptionRegistry

```java
/**
 * Tracks active market data subscriptions.
 *
 * <p>Primary index is instrument-keyed for hot-path iteration
 * (all subscribers for a given instrument on each book change).
 * Secondary index is session-keyed for efficient cleanup on disconnect.</p>
 *
 * <p>Thread safety: mutated by the MarketDataAcceptor thread (subscribe,
 * unsubscribe, disconnect). Read by the BookChangeConsumer thread and
 * IoDispatcher. Access is coordinated by the single-threaded market-data
 * event loop -- subscribes and unsubscribes are processed as events
 * within the BookChangeConsumer loop to avoid concurrent modification.</p>
 */
public class SubscriptionRegistry {

    // Hot-path: iterate all subscribers for instrument X
    private final java.util.Map<Integer, java.util.List<SubscriberHandle>> byInstrument;

    // Cold-path: cleanup on disconnect
    private final java.util.Map<Integer, java.util.Set<Integer>> bySession;

    public void subscribe(int sessionId, int instrumentId, SubscriberHandle handle) { ... }

    public void unsubscribe(int sessionId, int instrumentId) { ... }

    /**
     * Removes all subscriptions for the given session.
     * Called on FIX Logout or session disconnect.
     */
    public void removeSession(int sessionId) { ... }

    /**
     * Returns the list of subscriber handles for the given instrument.
     * Used by IoDispatcher on the hot path.
     *
     * @return subscriber list; may be empty; never null
     */
    public java.util.List<SubscriberHandle> subscribersFor(int instrumentId) { ... }
}
```

### 5.6 IoDispatcher and IoThread

```java
/**
 * Distributes pre-encoded snapshot bodies to I/O threads.
 *
 * <p>For each book change, copies the encoded body into the pending
 * slot of every subscribed subscriber, then signals the owning I/O threads.</p>
 */
public class IoDispatcher {

    private final IoThread[] ioThreads;
    private final SubscriptionRegistry registry;

    /**
     * Dispatches a pre-encoded snapshot to all subscribers of the given instrument.
     *
     * @param instrumentId the instrument identity
     * @param encodedBody  the pre-encoded FIX body bytes
     * @param length       number of valid bytes in encodedBody
     */
    public void dispatch(int instrumentId, byte[] encodedBody, int length) {
        java.util.List<SubscriberHandle> subscribers = registry.subscribersFor(instrumentId);
        for (int i = 0; i < subscribers.size(); i++) {
            SubscriberHandle sub = subscribers.get(i);
            IoThread owningThread = ioThreads[sub.ioThreadIndex()];
            owningThread.setPending(sub.subscriberIndex(), instrumentId, encodedBody, length);
        }
        for (IoThread thread : ioThreads) {
            thread.signal();
        }
    }
}
```

```java
/**
 * One of K I/O threads that perform non-blocking socket writes.
 *
 * <p>Each thread owns a disjoint partition of subscribers. No contention
 * between threads. Maintains per-subscriber pending slots for coalescing.</p>
 *
 * <p>Fairness: write order rotates per cycle (round-robin start offset)
 * so no subscriber consistently receives first or last write position.</p>
 */
public class IoThread implements Runnable {

    private final int threadIndex;

    // Pending slots: pendingBody[subscriberIndex][instrumentId]
    // Overwritten on each dispatch (coalescing)
    private final java.util.Map<Integer, java.util.Map<Integer, PendingSlot>> pendingSlots;

    private int writeStartOffset = 0;

    /**
     * Sets (or overwrites) the pending snapshot for a subscriber/instrument pair.
     * Called by IoDispatcher from the market-data thread.
     *
     * <p>If the slot already contains an unwritten snapshot, increments
     * the coalesced counter for that subscriber.</p>
     */
    public void setPending(int subscriberIndex, int instrumentId,
                           byte[] body, int length) {
        // Copy body into the subscriber's slot (not a reference -- owned copy)
        PendingSlot slot = getOrCreateSlot(subscriberIndex, instrumentId);
        System.arraycopy(body, 0, slot.body, 0, length);
        slot.length = length;
        if (slot.dirty) {
            // Previous snapshot was not yet written -- coalesced
            slot.coalescedCount++;
        }
        slot.dirty = true;
    }

    @Override
    public void run() {
        while (!Thread.currentThread().isInterrupted()) {
            waitForSignal();
            writeAllPending();
        }
    }

    private void writeAllPending() {
        // Rotate start offset for fairness
        int subscriberCount = subscriberPartition.size();
        for (int i = 0; i < subscriberCount; i++) {
            int idx = (writeStartOffset + i) % subscriberCount;
            SubscriberHandle sub = subscriberPartition.get(idx);
            writePendingForSubscriber(sub);
        }
        writeStartOffset = (writeStartOffset + 1) % Math.max(1, subscriberCount);
    }
}
```

### 5.7 MarketDataAcceptor

```java
/**
 * QuickFIX/J Application implementation for the market data FIX acceptor.
 *
 * <p>Runs on a separate port ({@code market.market-data.port}) from
 * order entry. Handles MarketDataRequest (V) subscribe and unsubscribe.
 * Started only when the market data lease is held (Topology B/C).</p>
 *
 * <p>Thread safety: QFJ callbacks run on QFJ's session threads.
 * Subscribe/unsubscribe requests are enqueued as events for the
 * BookChangeConsumer thread to process, avoiding concurrent
 * modification of SubscriptionRegistry.</p>
 */
public class MarketDataAcceptor {

    private final SubscriptionRegistry registry;
    private final SnapshotPublisher snapshotPublisher;
    private final DepthCacheStore depthCacheStore;
    private final MarketDataLeaseHolder leaseHolder;

    /**
     * Called by QFJ on inbound MarketDataRequest (MsgType=V).
     *
     * <p>Processing:</p>
     * <ol>
     *   <li>Parse SubscriptionRequestType (263):
     *       1=Subscribe, 2=Unsubscribe</li>
     *   <li>For each NoRelatedSym entry, resolve Symbol to instrumentId</li>
     *   <li>Unknown symbol: send MarketDataRequestReject (Y) with
     *       MDReqRejReason=0</li>
     *   <li>Subscribe: add to registry, send immediate snapshot from DepthCache</li>
     *   <li>Unsubscribe: remove from registry</li>
     * </ol>
     */
    public void onMessage(/* MarketDataRequest msg, SessionID sessionID */) { ... }

    /**
     * Called by QFJ on session disconnect/logout.
     * Removes all subscriptions for the disconnected session.
     */
    public void onLogout(/* SessionID sessionID */) { ... }
}
```

### 5.8 MarketDataLeaseHolder

```java
/**
 * Wraps a LeaseManager for the market-data layer.
 *
 * <p>Lease key: {@code market/market-data/lease}. Heartbeats on a
 * background thread at half the TTL interval. Exposes {@code isHeld()}
 * to gate MarketDataAcceptor startup and SnapshotPublisher writes.</p>
 *
 * <p>In Topology A: wraps InMemoryLeaseManager (always held).
 * In Topology B/C: wraps EtcdLeaseManager.</p>
 */
public class MarketDataLeaseHolder {

    private final LeaseManager leaseManager;
    private volatile long fencingToken = -1;

    public boolean isHeld() {
        return leaseManager.isHeld();
    }

    public long currentFencingToken() {
        return fencingToken;
    }

    /**
     * Attempts to acquire the lease. On success, starts the FIX acceptor
     * and begins publishing snapshots.
     */
    public boolean tryAcquire() {
        long token = leaseManager.tryAcquire();
        if (token >= 0) {
            this.fencingToken = token;
            return true;
        }
        return false;
    }

    /**
     * Called periodically by a background heartbeat thread.
     */
    public void heartbeat() {
        leaseManager.heartbeat(fencingToken);
    }

    public void release() {
        leaseManager.release(fencingToken);
        this.fencingToken = -1;
    }
}
```

### 5.9 SnapshotPublisher

```java
/**
 * Sends MarketDataSnapshotFullRefresh to individual subscribers.
 *
 * <p>Used for two scenarios:</p>
 * <ol>
 *   <li>Initial subscription snapshot: encodes from DepthCacheEntry
 *       and writes directly to the subscriber's QFJ session</li>
 *   <li>On-demand snapshot: same as above, triggered by re-subscribe
 *       after reconnect</li>
 * </ol>
 *
 * <p>Pre-publish lease check (Feature 013 Rule 4 / T2-22): {@code SnapshotPublisher}
 * calls {@code MarketDataLeaseHolder.isHeld()} immediately before writing each
 * {@code MarketDataSnapshotFullRefresh} to any subscriber session. This check is
 * part of the write loop — it executes on every invocation of
 * {@code publishSnapshot()}, not just at startup or on lease transitions.
 * If {@code isHeld()} returns {@code false}, the write is suppressed and a WARN is
 * logged: {@code "SnapshotPublisher: lease no longer held — suspending FIX publication"}.
 * In Topology A ({@code InMemoryLeaseManager}), {@code isHeld()} always returns
 * {@code true} and the check has no overhead beyond the method call.</p>
 *
 * <p>In standby role, publishing is suppressed but DepthCache is still
 * kept current.</p>
 */
public class SnapshotPublisher {

    private final SnapshotEncoder encoder;
    private final MarketDataLeaseHolder leaseHolder;

    /**
     * Sends a snapshot for the given instrument to a single subscriber.
     *
     * <p>Pre-publish lease check (Feature 013 Rule 4): calls {@code leaseHolder.isHeld()}
     * before the FIX write. If the check fails, suppresses the write and logs WARN.
     * Does not send FIX {@code Logout} on lease loss -- FIX session termination is
     * handled independently by the session layer on TCP/keepalive failure.</p>
     *
     * @param entry     the DepthCacheEntry to encode
     * @param sessionId the QFJ session to write to
     */
    public void publishSnapshot(DepthCacheEntry entry, /* SessionID */ Object sessionId) {
        if (!leaseHolder.isHeld()) {
            return;
        }
        // Encode FIX message from DepthCacheEntry and send via QFJ
    }
}
```

### 5.10 MarketDataStandbyLagMonitor

```java
/**
 * Monitors how far the local BookChanged stream reader lags behind the
 * stream's current tail. Active in both primary and standby processes.
 *
 * <p>Called from within the {@code BookChangeConsumer} event loop
 * (single md-consumer thread, T6) at approximately 1-second intervals
 * via a simple timestamp gate -- no separate scheduler thread is needed.</p>
 *
 * <p>Thread safety: {@code checkLag()} is called exclusively from T6.
 * {@code currentLag()} returns a {@code volatile long} and may be called
 * safely from any thread (e.g. the admin API request thread via
 * {@code MarketDataHandoffGate}).</p>
 */
public class MarketDataStandbyLagMonitor {

    private final BookChangedStreamPositionProvider streamPositionProvider;
    private final BookChangeConsumer bookChangeConsumer;  // read lastAppliedPosition()
    private final long alertThreshold;    // market.market-data.ha.standby-lag-alert-threshold
    private volatile long lastComputedLag = 0L;

    // Agrona off-heap counter slot for metric export
    private final org.agrona.concurrent.AtomicCounter lagCounter;

    /**
     * Computes the current lag and applies side effects (WARN log, metric update).
     * Called from the T6 event loop at ~1-second intervals.
     *
     * @return current lag in BookChanged events (tail position - last-applied position)
     */
    public long checkLag() {
        long tailPosition  = streamPositionProvider.tailPosition();
        long lastApplied   = bookChangeConsumer.lastAppliedPosition();
        long lag           = tailPosition - lastApplied;
        lastComputedLag    = lag;
        lagCounter.set(lag);
        if (lag > alertThreshold) {
            // Log WARN via async logger (allocation-free on T6)
        }
        return lag;
    }

    /**
     * Returns the most recently computed lag without recomputing or emitting
     * side effects. Safe to call from any thread (volatile read).
     *
     * <p>Called by {@link MarketDataHandoffGate} on the admin API request thread
     * before a planned handoff to verify preconditions.</p>
     */
    public long currentLag() {
        return lastComputedLag;
    }
}
```

**Constructor dependencies:**

| Parameter | Type | Source |
|-----------|------|--------|
| `streamPositionProvider` | `BookChangedStreamPositionProvider` | Injected by `market-app`; topology-specific implementation selected at wiring time |
| `bookChangeConsumer` | `BookChangeConsumer` | Same bean; `lastAppliedPosition()` is a package-visible `long` field incremented by the T6 loop |
| `alertThreshold` | `long` | `market.market-data.ha.standby-lag-alert-threshold` (default 1000) |
| `lagCounter` | `AtomicCounter` | Allocated from the `CountersManager` by `market-app` with key `marketdata.ha.standby.lag.events` |

**Configuration keys:** `market.market-data.ha.standby-lag-alert-threshold` (alert trigger); `market.market-data.ha.handoff-max-lag-events` (used by `MarketDataHandoffGate`, not this class).

---

### 5.11 MarketDataHandoffGate

```java
/**
 * Validates preconditions for a planned primary-to-standby handoff and
 * executes the primary-side shutdown sequence.
 *
 * <p>Called from the admin API request thread (Feature 021).
 * All subordinate calls are either thread-safe per their respective
 * library contracts or serialised through the T6 event loop.</p>
 *
 * <p>Thread safety: {@code tryHandoff()} itself is not re-entrant; the
 * admin API layer is responsible for ensuring at most one concurrent
 * handoff attempt. All read/write operations within the method are
 * individually thread-safe (see Concurrency Notes, §9).</p>
 */
public class MarketDataHandoffGate {

    private final MarketDataStandbyLagMonitor lagMonitor;
    private final long handoffMaxLagEvents;   // market.market-data.ha.handoff-max-lag-events
    private final IoDispatcher ioDispatcher;
    private final SnapshotPublisher snapshotPublisher;
    private final MarketDataAcceptor marketDataAcceptor;
    private final MarketDataLeaseHolder leaseHolder;
    private final long awaitSessionsClosedTimeoutMs;  // market.market-data.ha.handoff-session-close-timeout-ms

    /**
     * Attempts a planned handoff.
     *
     * <ol>
     *   <li>Reject if this process does not hold the lease.</li>
     *   <li>Reject if standby lag exceeds {@code handoffMaxLagEvents}.</li>
     *   <li>Complete in-flight publications ({@code IoDispatcher.awaitDrained()}).</li>
     *   <li>Send FIX Logout to all connected market data subscribers.</li>
     *   <li>Wait for all FIX sessions to close; log ERROR and continue on timeout.</li>
     *   <li>Release the etcd lease.</li>
     * </ol>
     *
     * @return {@link HandoffResult#OK} on success,
     *         {@link HandoffResult#LAG_TOO_HIGH} if standby lag exceeds bound,
     *         {@link HandoffResult#NOT_PRIMARY} if this process does not hold the lease
     */
    public HandoffResult tryHandoff() {
        if (!leaseHolder.isHeld()) {
            return HandoffResult.NOT_PRIMARY;
        }
        if (lagMonitor.currentLag() > handoffMaxLagEvents) {
            return HandoffResult.LAG_TOO_HIGH;
        }
        ioDispatcher.awaitDrained();
        marketDataAcceptor.sendLogoutToAllSessions();
        boolean closed = marketDataAcceptor.awaitAllSessionsClosed(awaitSessionsClosedTimeoutMs);
        if (!closed) {
            // Log ERROR; increment marketdata.ha.handoff.timeout.total; proceed anyway
        }
        leaseHolder.release();
        return HandoffResult.OK;
    }

    public enum HandoffResult { OK, LAG_TOO_HIGH, NOT_PRIMARY }
}
```

**Constructor dependencies:**

| Parameter | Type | Source |
|-----------|------|--------|
| `lagMonitor` | `MarketDataStandbyLagMonitor` | Same bean |
| `handoffMaxLagEvents` | `long` | `market.market-data.ha.handoff-max-lag-events` (default 100) |
| `ioDispatcher` | `IoDispatcher` | Same bean |
| `snapshotPublisher` | `SnapshotPublisher` | Same bean |
| `marketDataAcceptor` | `MarketDataAcceptor` | Same bean |
| `leaseHolder` | `MarketDataLeaseHolder` | Same bean |
| `awaitSessionsClosedTimeoutMs` | `long` | `market.market-data.ha.handoff-session-close-timeout-ms` (default 5000) |

**Configuration keys:** `market.market-data.ha.handoff-max-lag-events`; `market.market-data.ha.handoff-session-close-timeout-ms`.

---

### 5.12 BatchingTimeSeriesSink

```java
/**
 * Wraps any TimeSeriesSink with count-based and time-based batching.
 *
 * <p>Accumulates MarketDataPoint instances in a buffer. Flushes when
 * the buffer reaches {@code batchSize} entries or when
 * {@code flushIntervalMs} milliseconds have elapsed since the last flush.</p>
 *
 * <p>Thread safety: called only from the single SinkThread.</p>
 */
public class BatchingTimeSeriesSink implements TimeSeriesSink {

    private final TimeSeriesSink delegate;
    private final int batchSize;
    private final long flushIntervalMs;
    private final java.util.List<MarketDataPoint> buffer;
    private long lastFlushTimeMs;

    public BatchingTimeSeriesSink(TimeSeriesSink delegate, int batchSize, long flushIntervalMs) {
        this.delegate = delegate;
        this.batchSize = batchSize;
        this.flushIntervalMs = flushIntervalMs;
        this.buffer = new java.util.ArrayList<>(batchSize);
        this.lastFlushTimeMs = System.currentTimeMillis();
    }

    @Override
    public void write(MarketDataPoint point) {
        buffer.add(point);
        if (buffer.size() >= batchSize) {
            flushBatch();
        }
    }

    /**
     * Called periodically by SinkThread to check time-based flush threshold.
     */
    public void checkTimeFlush() {
        if (!buffer.isEmpty() &&
            System.currentTimeMillis() - lastFlushTimeMs >= flushIntervalMs) {
            flushBatch();
        }
    }

    private void flushBatch() {
        delegate.writeBatch(buffer);
        buffer.clear();
        lastFlushTimeMs = System.currentTimeMillis();
    }

    @Override
    public void flush() {
        if (!buffer.isEmpty()) {
            flushBatch();
        }
        delegate.flush();
    }

    @Override
    public void close() {
        flush();
        delegate.close();
    }

    // writeBatch delegates directly
    @Override
    public void writeBatch(java.util.List<MarketDataPoint> points) {
        delegate.writeBatch(points);
    }
}
```

### 5.13 MarketDataPoint

```java
/**
 * Immutable snapshot of market data for a single instrument at a point in time.
 *
 * <p>Carries all field-group data needed for time-series persistence.
 * Fields from disabled field groups are zero/null.</p>
 */
public record MarketDataPoint(
    long instrumentId,
    long timestampNanos,
    int bidCount,
    int askCount,
    long[] bidPrices,
    long[] bidQtys,
    long[] askPrices,
    long[] askQtys,
    int[] bidOrderCounts,   // null if ORDER_COUNT disabled
    int[] askOrderCounts,   // null if ORDER_COUNT disabled
    long lastPx,            // 0 if LAST_TRADE disabled
    long lastQty,           // 0 if LAST_TRADE disabled
    int tradingStatus,      // 0 if TRADING_STATUS disabled
    long highPx,            // 0 if SESSION_STATS disabled
    long lowPx,             // 0 if SESSION_STATS disabled
    long openPx,            // 0 if SESSION_STATS disabled
    long closePx,           // 0 if SESSION_STATS disabled
    long totalVolume        // 0 if SESSION_STATS disabled
) {}
```

---

## 6. Configuration

All properties under `market.market-data.*`:

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `port` | int | 9877 | FIX acceptor port for market data subscribers (separate from order-entry port) |
| `depth` | int (positive) | 1 | Number of price levels per side in snapshots; server-wide; FIX tag 264 is ignored |
| `pool-size` | int (min: 2) | 4 | Pre-allocated `DirectBuffer` pool size per instrument for `BookChanged` transfer |
| `queue-capacity` | int | 16 | `BookChanged` SPSC queue capacity per instrument |
| `io-threads` | int (positive) | 1 | Number of I/O threads in the fan-out pool |
| `fields` | ordered list of `FieldGroup` | `[DEPTH]` | Field groups included in snapshots; `DEPTH` is always implicitly enabled |
| `relay.enabled` | boolean | `false` | Enable multi-process relay fan-out tree |
| `relay.role` | `primary` / `relay` | -- | Whether this process encodes snapshots or only fans out |
| `relay.channel` | URI string | -- | Internal channel URI. Topology B: `chronicle:///var/data/md-relay`. Topology C: `aeron:udp?endpoint=primary-host:40456\|control=primary-host:40457\|control-mode=dynamic` (MDC) or `aeron:ipc` when relay is co-located with primary for test. Plain TCP is not supported — relay transport tracks the matching→market-data transport (Chronicle in B, Aeron in C) to avoid running a second cross-host socket server. |
| `relay.aeron.stream-id` | int | 1002 | Aeron stream ID for the relay publication (Topology C). Distinct from the BookChanged stream (`aeron.stream-id`, default 1001); both share the same MediaDriver. |
| `relay.count` | int | -- | Number of relay processes (monitoring only; not enforced) |
| `sink.enabled` | boolean | `false` | Enable time-series database capture |
| `sink.type` | `questdb` / `timescaledb` / `influxdb` | -- | Selects the auto-configured `TimeSeriesSink` implementation |
| `sink.batch-size` | int | 1000 | Maximum data points per batch write |
| `sink.flush-interval-ms` | int | 1000 | Maximum time between flushes (ms) |
| `sink.queue-capacity` | int | 65536 | SPSC queue capacity between market-data thread and sink thread |
| `lease.etcd.lease-key` | string | `market/market-data/lease` | etcd key for the market-data primary/standby lease (Topology B/C) |
| `lease.etcd.ttl-seconds` | int | 10 | Lease TTL in seconds; governs unplanned failover detection window; must be ≥ 2 × `heartbeat-interval-seconds` |
| `lease.etcd.heartbeat-interval-seconds` | int | 3 | Primary lease heartbeat renewal interval; validated at startup: must be `<= ttl-seconds / 2` |
| `ha.standby-lag-alert-threshold` | long | 1000 | Standby lag (BookChanged events) above which `MarketDataStandbyLagMonitor` emits WARN and increments the lag counter |
| `ha.handoff-max-lag-events` | long | 100 | Maximum standby lag (events) for a planned handoff to proceed; `MarketDataHandoffGate` returns `LAG_TOO_HIGH` if exceeded; should be `< standby-lag-alert-threshold` (warned by `MarketConfigValidator`) |
| `ha.handoff-session-close-timeout-ms` | long | 5000 | Maximum time `MarketDataHandoffGate` waits for all FIX sessions to close after sending Logout before proceeding with lease release |
| `book-changed-log-dir` | path | (required Topology B) | Chronicle Queue directory shared between the matching-layer `BookChangedLogWriter` and both primary and standby md-process tailers; validated by `MarketConfigValidator` to exist when topology is B |
| `aeron.channel` | string | (required Topology C) | Aeron channel URI for the BookChanged multicast stream |
| `aeron.stream-id` | int | 1001 | Aeron stream ID for the BookChanged publication |
| `aeron.term-buffer-length` | int (bytes) | 33554432 | Aeron term buffer length; must be a power of 2; increase if standby consistently shows lag under high throughput |
| `aeron.publication-linger-timeout-ns` | long (ns) | 5000000000 | Aeron linger timeout after last subscriber disconnects |

**Validation rules enforced by `MarketConfigValidator`:**

- `lease.etcd.heartbeat-interval-seconds <= lease.etcd.ttl-seconds / 2` — startup fails with a descriptive error message naming both keys.
- `ha.handoff-max-lag-events < ha.standby-lag-alert-threshold` — startup WARN (alert must fire before handoff gate blocks).
- `book-changed-log-dir` is set and the directory exists when `market.topology` is `B` — startup fails if absent.

**`MarketProperties` nested record extension** (Topology B/C config additions wired by `market-app`):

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
    LeaseConfig lease,          // new (Topology B/C)
    HaConfig ha,                // new (Topology B/C)
    String bookChangedLogDir,   // new (Topology B)
    AeronConfig aeron           // new (Topology C)
) { ... }

public record LeaseConfig(
    String leaseKey,
    int ttlSeconds,
    int heartbeatIntervalSeconds
) { ... }

public record HaConfig(
    long standbyLagAlertThreshold,
    long handoffMaxLagEvents,
    long handoffSessionCloseTimeoutMs
) { ... }
```

---

## 7. Metrics

All metrics use Agrona off-heap counters. The `MetricsReporter` in `market-app` bridges these counters into the Micrometer registry at the configured reporting interval.

| Metric Name | Type | Description |
|-------------|------|-------------|
| `market.data.book_changed.received` | Counter | Total `BookChanged` events received from matching layer |
| `market.data.book_changed.dropped` | Counter | Events dropped due to pool exhaustion or queue full on matching thread |
| `market.data.snapshot.encoded` | Counter | Snapshots encoded by `SnapshotEncoder` |
| `market.data.snapshot.dispatched` | Counter | Snapshot dispatches to I/O thread pool (one per subscriber per instrument) |
| `market.data.subscriber.coalesced` | Counter (per subscriber) | Pending snapshots overwritten before delivery (slow consumer signal) |
| `market.data.subscriber.written` | Counter | Socket writes completed by I/O threads |
| `market.data.subscriber.write_failed` | Counter | Non-blocking socket writes that returned EAGAIN |
| `market.data.subscription.active` | Gauge | Current number of active `(session, instrument)` subscriptions |
| `market.data.subscriber.count` | Gauge | Current number of connected market data sessions |
| `market.data.sink.offered` | Counter | Data points offered to the sink SPSC queue |
| `market.data.sink.dropped` | Counter | Data points dropped due to sink SPSC queue full |
| `market.data.sink.written` | Counter | Data points written to the `TimeSeriesSink` |
| `market.data.lease.held` | Gauge | 1 if market data lease is held (primary role); 0 if standby |
| `marketdata.ha.standby.lag.events` | Gauge | Current lag between the BookChanged stream tail and this process's last-applied position (Agrona counter, updated by `MarketDataStandbyLagMonitor.checkLag()` at ~1-second intervals) |
| `marketdata.ha.heartbeat.miss.total` | Counter | Cumulative count of failed lease heartbeat renewals; non-zero value indicates etcd connectivity issues |
| `marketdata.ha.handoff.timeout.total` | Counter | Cumulative count of planned handoffs where `awaitAllSessionsClosed` timed out; lease was still released |

---

## 8. Module Dependencies

### Compile-Time

| Dependency | Purpose |
|-----------|---------|
| `market-api` | `BookChanged`, `PriceReference`, `LeaseManager`, `SortedLongKeyMap` interfaces and types |

### Runtime (injected by `market-app`)

| Dependency | Purpose | Topology |
|-----------|---------|----------|
| QuickFIX/J | FIX market data acceptor on port B | All |
| JCTools | `SpscArrayQueue` for buffer pool, BookChanged queue, sink queue | All |
| Chronicle Queue | `BookChangedLogTransport` (tailer) | B |
| Aeron | `BookChangedLogTransport` (subscriber) | C |
| Agrona | Off-heap counters, `Int2ObjectHashMap`, `DirectBuffer` for buffer pool | B / C |

### Downstream (dependent on this module)

| Module | Purpose |
|--------|---------|
| `market-sink-questdb` | QuestDB `TimeSeriesSink` implementation |
| `market-sink-timescaledb` | TimescaleDB `TimeSeriesSink` implementation |
| `market-sink-influxdb` | InfluxDB `TimeSeriesSink` implementation |

---

## 9. Threading Model

```
[Matching Thread(s)]
    |
    | SpscArrayQueue<BookChanged> (one per instrument)
    | SpscArrayQueue<FillEvent> (optional, shared across instruments)
    | SpscArrayQueue<PhaseChangeEvent> (optional, shared across instruments)
    v
[BookChangeConsumer Thread]  -- single thread
    |
    | Updates DepthCacheStore
    | Encodes via SnapshotEncoder
    | Copies encoded body into I/O thread pending slots via IoDispatcher
    | Offers MarketDataPoint to sink SPSC queue (optional)
    |
    +---> [IoThread 0]  -- owns subscriber partition 0, K, 2K, ...
    +---> [IoThread 1]  -- owns subscriber partition 1, K+1, 2K+1, ...
    +---> [IoThread K-1]
    |
    +---> [SinkThread]  -- drains sink SPSC queue, delegates to BatchingTimeSeriesSink
    |
[MarketDataAcceptor]  -- QFJ session threads (subscribe/unsubscribe/disconnect)
    |
    | Enqueues subscription commands to BookChangeConsumer event queue
    v
[MarketDataLeaseHolder]  -- background heartbeat thread (Topology B/C)
```

**Key invariants:**
- `DepthCacheStore` is accessed only by the `BookChangeConsumer` thread.
- `SubscriptionRegistry` mutations are processed within the `BookChangeConsumer` event loop (enqueued from `MarketDataAcceptor` threads).
- Each `IoThread` owns a disjoint subscriber partition -- no contention.
- The `SinkThread` is fully decoupled from the market-data thread via a non-blocking SPSC queue with drop-on-full policy.
- `MarketDataStandbyLagMonitor.checkLag()` runs exclusively on the `BookChangeConsumer` thread (T6). `currentLag()` is a volatile read safe from any thread.
- `MarketDataHandoffGate.tryHandoff()` runs on the admin API request thread. Its cross-thread calls are individually thread-safe: `lagMonitor.currentLag()` is volatile, `IoDispatcher.awaitDrained()` uses a countdown, `MarketDataAcceptor.sendLogoutToAllSessions()` uses QFJ thread-safe `Session.logout()`, and `leaseHolder.release()` does a single etcd write.
- `BookChangedStreamPositionProvider.tailPosition()` reads Chronicle Queue / Aeron position counters, which are concurrency-safe per their respective library contracts.

---

## 10. Graceful Shutdown

The market-data module participates in the system-wide graceful shutdown sequence (see runtime-view.md Scenario 12). The shutdown order within the module:

1. **Stop accepting new subscriptions**: `MarketDataAcceptor` stops accepting new FIX Logons.
2. **Drain BookChanged queue**: `BookChangeConsumer` processes all remaining events from the matching layer.
3. **Final dispatch**: encode and dispatch the last pending snapshots to I/O threads.
4. **Drain I/O threads**: wait for all pending slots to be written to sockets.
5. **Close FIX sessions**: send FIX Logout to all connected subscribers.
6. **Drain sink queue**: if sink is enabled, `SinkThread` drains remaining data points, calls `BatchingTimeSeriesSink.flush()` and `close()`.
7. **Release lease**: `MarketDataLeaseHolder.release()`.
8. **Close relay channel**: if relay mode is active, close the `RelayChannel`.

---

## 11. Design Notes

### 11.1 Why serialize-once + I/O thread pool

Thread-per-subscriber re-encodes N times, causes cross-core cache contention on `DepthCacheStore`, and does not scale with subscriber count. Encoding the snapshot body once and fanning out pre-encoded bytes via a bounded I/O thread pool eliminates redundant work and bounds resource usage regardless of subscriber count.

### 11.2 Why copy-into-slot coalescing (not reference counting)

A depth-10 snapshot is approximately 640 bytes. The copy cost is trivial. Reference counting adds atomic operations and shared-buffer lifetime complexity for negligible benefit at this message size. The copy model also eliminates all shared-buffer ownership concerns between the market-data thread and I/O threads.

### 11.3 Why pool model (not single-slot swap)

A single-slot swap-pointer model coalesces consecutive `BookChanged` events at the matching-to-marketdata boundary, discarding intermediate book states. This makes it impossible to produce a correct incremental feed (delta stream) without a separate book-state diff mechanism. The pool model preserves every event in FIFO order, matching the pattern used by CME MDP 3.0 and Nasdaq ITCH.

### 11.4 Why TimeSeriesSink is defined here (not in market-api)

The `TimeSeriesSink` interface and `MarketDataPoint` record are market-data-specific concerns. Placing them in `market-api` would pollute the shared dependency root with types relevant only to the market-data layer and its optional sink modules. Sink modules depend on `market-marketdata` for the interface -- not on `market-api`.

### 11.5 Standby role behaviour

In Topology B/C, the standby market-data process continuously tails the `BookChanged` log and keeps `DepthCacheStore` current. It does not start the FIX acceptor or publish snapshots. On lease acquisition, the standby starts the acceptor and begins publishing immediately with a fully warm cache. Subscribers must reconnect and re-subscribe; `SubscriptionRegistry` is rebuilt organically -- not replicated between primary and standby.

### 11.6 Relationship to BookChanged event from market-api

The `BookChanged` interface (defined in `market-api`, section 4.3) is the contract between the matching layer and this module. The matching thread writes depth snapshots into pre-allocated `DirectBuffer`s and enqueues buffer references. `BookChangeConsumer` reads through the `BookChanged` accessor interface and releases buffers back to the pool. The module never depends on the concrete buffer implementation -- it programs against the interface.

### 11.7 FieldGroup configuration and event queue creation

If no enabled field group requires fill events (`LAST_TRADE` and `SESSION_STATS` both disabled), the fill-event SPSC queue is not created. Similarly, if `TRADING_STATUS` and `SESSION_STATS` are both disabled, the phase-change queue is not created. This ensures zero overhead when optional field groups are not configured.

### 11.8 Naming clarification: DepthCacheEntry, DepthCacheStore, and DepthCache

`java-conventions.md` references `DepthCache` in the market-marketdata class table. This module design uses two distinct names to separate concerns:

- **`DepthCacheEntry`** (`com.soliscode.market.marketdata.DepthCacheEntry`): the per-instrument depth state object. Holds bid/ask price and quantity arrays, order counts, last-trade fields, and session statistics. One instance per configured instrument.
- **`DepthCacheStore`** (`com.soliscode.market.marketdata.DepthCacheStore`): the container holding all `DepthCacheEntry` instances, backed by an `Int2ObjectHashMap<DepthCacheEntry>` (Agrona) keyed by `instrumentId` (int32, not int64 -- Agrona's `Int2ObjectHashMap` is used rather than `Long2ObjectHashMap` because `instrumentId` is an int32 field throughout the SBE schema and domain model). `DepthCacheStore` is the injectable bean registered with `market-app`; it is injected into `BookChangeConsumer`, `MarketDataAcceptor`, and `SnapshotPublisher`.

The `DepthCache` name used in `java-conventions.md` is an earlier shorthand that predates this design. The canonical names in this module are `DepthCacheEntry` (per-instrument) and `DepthCacheStore` (container). `market-app` wires `DepthCacheStore` as the bean -- not `DepthCacheEntry` and not `DepthCache`.

### 11.9 MarketDataStandbyLagMonitor — why called from T6, not a separate thread

A dedicated scheduler thread would require additional synchronisation to read `bookChangeConsumer.lastAppliedPosition()` safely (since T6 owns that field). Embedding the ~1-second check inside the T6 event loop via a timestamp gate avoids cross-thread coordination entirely: the read is lock-free and the counter write happens on the same thread that updates the position. The ~1-second granularity is coarse relative to the event processing rate; missing one check cycle by a few milliseconds has no correctness impact.

### 11.10 MarketDataHandoffGate — why not in market-app

`MarketDataHandoffGate` requires direct access to `MarketDataStandbyLagMonitor`, `IoDispatcher`, `MarketDataAcceptor`, and `MarketDataLeaseHolder` — all of which are private to the `market-marketdata` module. Placing the gate logic in `market-app` would require exposing internals as public API. Keeping it in `market-marketdata` preserves encapsulation; `market-app` wires the bean and registers it with the admin API endpoint (Feature 021).

### 11.11 BookChangedStreamPositionProvider — topology abstraction

The lag computation requires knowing the stream's current tail position, which is topology-specific (Chronicle Queue `lastIndex()` in Topology B, Aeron publication position in Topology C). The `BookChangedStreamPositionProvider` interface isolates this dependency. `MarketDataStandbyLagMonitor` programs against the interface; `market-app` injects the correct implementation at startup. The Topology A case uses a no-op provider that always returns the same position as `lastAppliedPosition()` (lag is always 0, consistent with the in-memory transport having no backlog).

---

## 12. Change Log

| Date | Change | Reason |
|------|--------|--------|
| 2026-03-18 | Fixed `DepthCacheStore` description in Class Inventory (Section 3) from `LongHashMap` to `Int2ObjectHashMap<DepthCacheEntry>` (Agrona, int32 key) | CM-02: `instrumentId` is int32 throughout the SBE schema; `Int2ObjectHashMap` avoids boxing and uses the correct key width; `Long2ObjectHashMap` would be incorrect |
| 2026-03-18 | Added `(int32 key)` and bean-exposure note to `DepthCacheStore` row in Class Inventory; added Design Note 11.8 clarifying `DepthCacheEntry` vs `DepthCacheStore` vs `DepthCache` naming | CM-02 / AL-08: `java-conventions.md` references `DepthCache` ambiguously; this note establishes `DepthCacheEntry` (per-instrument) and `DepthCacheStore` (container / injectable bean) as the canonical names and confirms `market-app` wires `DepthCacheStore` |
| 2026-03-18 | Updated `BookChangeConsumer` class detail: changed `SpscArrayQueue<FillEvent>` field type to `MessagePassingQueue<com.soliscode.market.api.FillEvent>`; added inline comment documenting that `market-app` wires both CLOB fill events (`InstrumentProcessor`) and RFQ fill events (`RfqTradeReporter`) into a single queue injected into `BookChangeConsumer`, using `MpscArrayQueue` when both sources are simultaneously active | AL-05: `FillEvent` is now defined in `market-api` as `com.soliscode.market.api.FillEvent`; the design must reference the canonical FQN and document that `market-app` wires both fill event producers into the single queue consumed here |
| 2026-03-18 | Expanded `SnapshotPublisher` class detail Javadoc to explicitly state that `isHeld()` is called immediately before each FIX write as part of the write loop (not just at startup), document the WARN log message on lease loss, and note that FIX session termination is handled independently | T2-22: Feature 013 Rule 4 specifies that `SnapshotPublisher` checks `MarketDataLeaseHolder.isHeld()` before each FIX write; the prior design mentioned the check but did not confirm it is embedded in the write loop on every invocation |
| 2026-03-18 | Added `MarketDataStandbyLagMonitor` and `MarketDataHandoffGate` to the package structure (Section 2) and class inventory (Section 3); added class details for both in Section 5 (§5.10 and §5.11); renumbered `BatchingTimeSeriesSink` to §5.12 and `MarketDataPoint` to §5.13; added `BookChangedStreamPositionProvider` package-private interface; added HA configuration keys (`lease.etcd.*`, `ha.*`, `book-changed-log-dir`, `aeron.*`) to Section 6 with `MarketProperties` record extension and `MarketConfigValidator` rules; added HA metrics (`marketdata.ha.standby.lag.events`, `marketdata.ha.heartbeat.miss.total`, `marketdata.ha.handoff.timeout.total`) to Section 7; added HA thread-safety invariants to Section 9; added Design Notes 11.9–11.11 | AL-16: Feature 013 market data HA specifies `MarketDataStandbyLagMonitor` and `MarketDataHandoffGate` as new classes in `market-marketdata`; both were absent from the class inventory |
