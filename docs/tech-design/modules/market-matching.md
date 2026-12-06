# market-matching Module Design

> Java design for the `market-matching` module -- the matching layer. Owns the order book, stop list, and matching engine for each instrument. Single-threaded per instrument, allocation-free hot path, no framework dependencies. Depends only on `market-api` at compile time.

**Package:** `com.soliscode.market.matching`

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| Annotation-free | ZERO Spring, QuickFIX/J, or any framework imports. All wiring happens in `market-app`. |
| Depends only on `market-api` | Compile-time dependency on `market-api` only. Chronicle Queue and jetcd are optional runtime dependencies (Topology B/C). |
| Allocation-free hot path | `OrderBook`, `StopList`, `ClobMatchingEngine`, `InstrumentProcessor` must not allocate heap objects per order. All pools pre-allocated at startup. |
| Single-threaded per instrument | Each `InstrumentProcessor` owns all mutable state for its assigned instruments. No locking, no concurrent access. |
| No transport or codec imports | `market-matching` never references `InProcessTransport`, `SbeCodec`, or any concrete transport/codec class. Layer boundaries are crossed via `Transport<C, E>` injected by `market-app`. |

---

## 2. Package Structure

```
com.soliscode.market.matching/
    ClobMatchingEngine.java          -- MatchingEngine implementation (price-time priority CLOB)
    OrderBook.java                   -- Bid/ask price-level structures wrapping SortedLongKeyMap
    OrderEntry.java                  -- Resting order record in the order book
    OrderEntryPool.java              -- Pre-allocated pool of OrderEntry instances
    OrderState.java                  -- Minimal per-order lifecycle state (status, leavesQty, cumQty, sessionId, firmId, accountId, iceberg fields)
    OrderStatePool.java              -- Pre-allocated pool of OrderState instances
    OrderManager.java                -- Order lifecycle, state tracking, session/firm/account-to-order indexes
    StopList.java                    -- Resting stop/stop-limit orders indexed by trigger price
    StopEntry.java                   -- Resting stop order record
    StopEntryPool.java               -- Pre-allocated pool of StopEntry instances
    InstrumentProcessor.java         -- Single-threaded owner of all mutable state per instrument
    MdSbeInstrumentRouter.java            -- Routes sequenced commands to owning InstrumentProcessor or AdminCommandProcessor
    MatchingThreadPool.java          -- Fixed-size thread pool; assigns instruments to threads
    // MutableMatchingCommand, MutableMatchingEvent, MutableBookChanged, MutablePriceReference
    // live in market-transport (com.soliscode.market.transport.inprocess) — canonical location.
    // Injected into InstrumentProcessor by market-app at construction time.
    BookChangedBuffer.java           -- Pre-allocated DirectBuffer wrapper for BookChanged events
    BookChangedBufferPool.java       -- Per-instrument pool of BookChangedBuffer instances
    EventLogWriter.java              -- Appends MatchingEvents to Chronicle Queue (no-op in Topology A)
    WatermarkStore.java              -- Reads/writes last processed sequencer-log position
    SnapshotWriter.java              -- Periodic order book + stop list serialisation
    SnapshotLoader.java              -- Startup: loads latest valid snapshot per instrument
    SequencerLogReplayer.java        -- Startup: replays sequencer log from snapshot position
    InMemoryLeaseManager.java        -- LeaseManager for Topology A (AtomicBoolean + AtomicLong)
    EtcdLeaseManager.java            -- LeaseManager for Topology B/C (jetcd TTL lease)
    LeaseHolder.java                 -- Background heartbeat thread; exposes isHeld()/currentFencingToken()
    PoolExhaustedException.java      -- Thrown when pool-exhaustion-policy = THROW
    InstrumentStateStore.java        -- Per-instrument TradingState map (single-threaded LongHashMap version in matching layer)
    AuctionManager.java              -- Orchestrates auction lifecycle for a single instrument (Feature 016)
    MaxVolumeAuctionStrategy.java    -- AuctionStrategy: max-volume price selection (Feature 016)
    MaxVolumeMidpointAuctionStrategy.java -- AuctionStrategy: max-volume midpoint tie-breaking (Feature 016)
    CircuitBreakerMonitor.java       -- Evaluates fill prices against circuit breaker band (Feature 016)
    PostCloseManager.java            -- Enforces POST_CLOSE order validation (Feature 016)
    ClosingPriceStore.java           -- Records and retrieves official closing price per instrument (Feature 016)
    AdminCommandProcessor.java       -- Applies sequenced admin commands: state transitions and kill-switch ops (Feature 021)
    StandbyLagMonitor.java           -- Monitors sequencer log lag in standby role (Feature 012)
    MatchingHaMetrics.java           -- Agrona counter slot name constants for HA metrics (Feature 012)
    IcebergPriorityMode.java         -- Enum: SAME_PRIORITY | DISPLAY_FIRST; governs hidden-reserve refill priority (Feature 023)
    IcebergDisplayChangePriority.java -- Enum: RESET | PRESERVE; priority behavior when displayed clip qty changes on cancel/replace (Feature 023)
    IcebergHiddenChangePriority.java -- Enum: RESET | PRESERVE; priority behavior when hidden reserve qty changes on cancel/replace (Feature 023)
```

---

## 3. Class Inventory

| Class | Responsibility | Hot Path? |
|-------|---------------|-----------|
| `ClobMatchingEngine` | `MatchingEngine` implementation; price-time priority CLOB with configurable SMP, collar, cancel-replace priority, no-liquidity mode | Yes |
| `OrderBook` | Manages bid/ask `SortedLongKeyMap<ArrayDeque<OrderEntry>>` structures; provides sweep iteration, depth traversal, insert/remove | Yes |
| `OrderEntry` | Value object: `orderId`, `price`, `quantity`, `entryNanos`, `accountId`, `firmId`, `displayQty`, `minQty`; pooled | Yes |
| `OrderEntryPool` | Fixed-size array-backed pool; `claim()` / `release()`; no allocation after construction | Yes |
| `OrderState` | Minimal lifecycle record: `status`, `leavesQty`, `cumQty`, `sessionId`, `side`, `orderType`, `firmId`, `accountId`; pooled | Yes |
| `OrderStatePool` | Fixed-size array-backed pool sized by `market.matching.order-state-pool-size` | Yes |
| `OrderManager` | `LongHashMap<OrderState>` keyed on `orderId`; session/firm/account-to-order indexes for CancelAll and kill switch; pool management; IOC/FOK residual handling; delegates matching to `MatchingEngine` | Yes |
| `StopList` | `SortedLongKeyMap<ArrayDeque<StopEntry>>` for buy/sell stops; `checkTriggers(highPx, lowPx)` with cascade depth limit | Yes |
| `StopEntry` | Value object: `orderId`, `stopPrice`, `orderType`, `limitPrice`, `side`, `quantity`, `accountId`, `firmId`, `sessionId`, `state`, `entryNanos`; pooled | Yes |
| `StopEntryPool` | Fixed-size pool shared with OrderState pool sizing | Yes |
| `InstrumentProcessor` | Single-threaded owner; dispatches commands through `OrderManager` and `MatchingEngine`; handles `StateTransition` commands (commandType=5) and kill-switch commands; T-0587: `BREACH_LEVEL` (13) cancels the firm's orders as a firm's kill switch when its action is `CANCEL_ALL` or `HALT`, and changes nothing otherwise; it keeps no state of it; emits events to transports; owns `StopList`, `BookChangedBufferPool`, `InstrumentStateStore`, `AuctionManager`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore` | Yes |
| `MdSbeInstrumentRouter` | Strips sequence header from `SequencedCommand`; routes MatchingCommand payloads to owning `InstrumentProcessor` by `instrumentId % poolSize`; routes AdminCommand frames (templateId=7) to `AdminCommandProcessor`; broadcasts `CANCEL_ALL` and `KILL_SWITCH_*` to all processors | Yes |
| `MatchingThreadPool` | Creates and manages matching threads; assigns instruments; lifecycle management | No (startup) |
| ~~`MutableMatchingCommand`~~ | **Moved to `market-transport`** (`com.soliscode.market.transport.inprocess`). Injected into `InstrumentProcessor` by `market-app`. | — |
| ~~`MutableMatchingEvent`~~ | **Moved to `market-transport`**. Injected by `market-app`. | — |
| ~~`MutableBookChanged`~~ | **Moved to `market-transport`**. | — |
| ~~`MutablePriceReference`~~ | **Moved to `market-transport`**. | — |
| `BookChangedBufferPool` | Per-instrument `SpscArrayQueue` of pre-allocated buffers for BookChanged events | Yes |
| `EventLogWriter` | Chronicle Queue appender for MatchingEvents; no-op in Topology A | No (off-path) |
| `WatermarkStore` | Metadata file read/write for last processed sequencer-log position | No (startup/shutdown) |
| `SnapshotWriter` | Serialises OrderBook + StopList per instrument to disk | No (background) |
| `SnapshotLoader` | Reads snapshot files on startup; rebuilds OrderBook + StopList | No (startup) |
| `SequencerLogReplayer` | Replays sequencer log from snapshot position; skips `seqNo <= lastApplied` | No (startup) |
| `InMemoryLeaseManager` | `LeaseManager` for Topology A | No |
| `EtcdLeaseManager` | `LeaseManager` for Topology B/C | No |
| `LeaseHolder` | Background heartbeat thread; gates event routing and synthetic command submission | No |
| `InstrumentStateStore` | `LongHashMap<TradingState>` keyed on `instrumentId`; per-instrument trading state, sub-phase, and daily intraday auction count; single-threaded (matching thread only); owns the public `transition(instrumentId, targetState)` method called by `AdminCommandProcessor` | Yes (read path) |
| `AuctionManager` | Orchestrates uncrossing for OPENING_AUCTION, CLOSING_AUCTION, and INTRADAY_AUCTION(UNCROSSING); one instance per instrument; calls `AuctionStrategy.uncross()` then synthesises fill commands | No (auction events only) |
| `MaxVolumeAuctionStrategy` | Stateless `AuctionStrategy` implementation: max-volume price selection with minimum-surplus / reference-price / high-price tie-breaking (Rule AU-2) | No (auction events only) |
| `MaxVolumeMidpointAuctionStrategy` | Stateless `AuctionStrategy` implementation: max-volume with midpoint tie-breaking (Rule AU-3) | No (auction events only) |
| `CircuitBreakerMonitor` | Checks fill prices against the configured band after each sweep; sets circuit breaker flag; tracks cooldown and daily cap | Yes (post-sweep) |
| `PostCloseManager` | Validates orders in POST_CLOSE state against closing price rules; delegates to `ClosingPriceStore` | Yes (per-order guard) |
| `ClosingPriceStore` | Pre-allocated `long[]` indexed by `instrumentId`; records official closing price; reset at day start | Yes (read) |
| `AdminCommandProcessor` | Applies sequenced admin commands arriving via `MdSbeInstrumentRouter`; handles instrument state transitions (`InstrumentStateStore.transition()`) and kill-switch commands (`OrderManager.cancelAllForSession/Firm/Account()`); single-threaded (admin-designated matching thread, thread 0 by convention) | No (operator path) |
| `ControlAck` (T-0587) | The acknowledgement of a venue-wide control command, one per command and shard: `KILL_SWITCH_ACK` for a `KILL_SWITCH_*` or `KILL_SWITCH_RELEASE`, `BREACH_LEVEL_ACK` for a `BREACH_LEVEL`, `BREACH_RELEASE_ACK` for a `BREACH_RELEASE` (T-0588, on a cluster only; `MatchingInstruments` applies nothing for it) (layouts in `EventType`'s Javadoc). A mutable event set again for each command, so acknowledging allocates nothing. `MatchingInstruments` writes it to the event log after the fan-out (`InstrumentProcessor.emitControlAck`); on a matching cluster, which has no event log, `MatchingClusteredService` writes it to the shard's output | No (operator path) |
| `StandbyLagMonitor` | Periodically reads the sequencer log tail and `InstrumentProcessor.lastAppliedSeqNo`; logs WARN and increments metric when lag exceeds threshold; runs on background thread (T9 or dedicated) | No (background) |
| `MatchingHaMetrics` | Static constants for Agrona counter slot names related to HA | No |
| `IcebergPriorityMode` | Enum governing how hidden-reserve clips are re-inserted after display clip exhaustion: `SAME_PRIORITY` (immediate refill at tail, equal time priority) or `DISPLAY_FIRST` (defer refill until all other displayed orders at the price level are consumed) | No (config) |
| `IcebergDisplayChangePriority` | Enum governing time-priority behavior when a cancel/replace changes the display clip quantity: `RESET` (remove and re-insert at tail, losing priority) or `PRESERVE` (update in place, queue position unchanged) | No (config) |
| `IcebergHiddenChangePriority` | Enum governing time-priority behavior when a cancel/replace changes only the hidden reserve (total qty change with display qty unchanged): `RESET` or `PRESERVE` | No (config) |

---

## 4. Interface Contracts

`market-matching` implements the following interfaces from `market-api`:

| Interface | Implementing Class | Notes |
|-----------|-------------------|-------|
| `MatchingEngine` | `ClobMatchingEngine` | Pluggable; future engines (pro-rata, auction) implement the same interface |
| `LeaseManager` | `InMemoryLeaseManager`, `EtcdLeaseManager` | Selected by topology config |
| `MatchingCommand` | `MutableMatchingCommand` | POJO for in-process use and synthetic stop trigger commands |
| `MatchingEvent` | `MutableMatchingEvent` | POJO for in-process event production |
| `BookChanged` | `MutableBookChanged` | POJO for in-process book-changed events |
| `PriceReference` | `MutablePriceReference` | POJO for in-process price-reference events |
| `AuctionStrategy` | `MaxVolumeAuctionStrategy`, `MaxVolumeMidpointAuctionStrategy` | Pluggable auction uncrossing; selected per instrument at startup |

---

## 5. Class Details

### 5.1 ClobMatchingEngine

The first `MatchingEngine` implementation. One instance per instrument, owned by `InstrumentProcessor`. Manages two `OrderBook` sides and executes price-time priority matching.

A cancel/replace whose new terms cross the book sweeps it before its `Replace` event, and the aggressor's fill events are marked `replaceFill` (T-0387; the resting orders' fills and every other fill are not). The session layer reports a marked fill of an order with a cancel/replace pending under the replace's `ClOrdID`, and other fills of an order with a request pending under its last accepted one. `EventRouter`, `MutableMatchingEventImpl.copyFrom`, `EventLogWriter` (a trailing byte), the SBE `MatchingEvent` (offset 149, schema version 16) and the cluster's copy carry it.

```java
public final class ClobMatchingEngine implements MatchingEngine {

    // Configuration (injected at construction, immutable)
    private final CancelReplacePriority cancelReplacePriority;
    private final SelfMatchPrevention smpMode;
    private final SelfMatchPreventionKey smpKey;
    private final MarketOrderNoLiquidity noLiquidityMode;
    private final MarketOrderPriceProtection priceProtection;
    private final int collarWidthBps;
    private final CollarReference collarReference;

    // State (single-threaded, no synchronization)
    private final OrderBook bids;    // key = Long.MAX_VALUE - price (descending price)
    private final OrderBook asks;    // key = price (ascending price)
    private final List<MatchingEvent> resultList;  // pre-allocated, reused per submit()
    private long sweepHighPx;    // highest fill price in current sweep
    private long sweepLowPx;     // lowest fill price in current sweep
    private long lastTradePx;    // most recent fill price for collar reference

    public ClobMatchingEngine(
            int maxPriceLevels,
            int maxOrdersPerLevel,
            CancelReplacePriority cancelReplacePriority,
            IcebergPriorityMode icebergPriorityMode,          // Feature 023
            IcebergDisplayChangePriority displayChangePriority, // Feature 023
            IcebergHiddenChangePriority hiddenChangePriority,   // Feature 023
            SelfMatchPrevention smpMode,
            SelfMatchPreventionKey smpKey,
            MarketOrderNoLiquidity noLiquidityMode,
            MarketOrderPriceProtection priceProtection,
            int collarWidthBps,
            CollarReference collarReference,
            OrderEntryPool orderEntryPool,
            ArrayDequePool<OrderEntry> dequePool) { ... }

    @Override
    public List<MatchingEvent> submit(MatchingCommand command) { ... }

    // FOK dry-run: read-only traversal, same filters as live sweep
    long computeFillableQty(MatchingCommand command) { ... }

    // Accessors for InstrumentProcessor
    long sweepHighPx() { return sweepHighPx; }
    long sweepLowPx()  { return sweepLowPx; }
    long lastTradePx() { return lastTradePx; }
    void setLastTradePx(long px) { this.lastTradePx = px; }
}
```

**Key behaviors:**

- **`submit(MatchingCommand)`**: Dispatches by `commandType()`:
  - `NEW_ORDER`: Determines order type, runs the sweep (or rest/stop-add), produces events.
  - `CANCEL`: Finds resting order in bids/asks or StopList; removes; produces `ExecType=Cancelled`.
  - `CANCEL_REPLACE`: Removes old order, re-inserts with new price/qty per cancel-replace priority mode.
  - `CANCEL_ALL`: Iterates session-to-order index; cancels each.

- **Multi-level sweep**: Iterates price levels from best to worst on the opposite side. At each level, iterates the `ArrayDeque` in FIFO order. Each resting order produces a fill event for both the aggressive and resting sides. Sweep tracks `sweepHighPx` and `sweepLowPx` for stop trigger evaluation.

- **Fill price**: Always the resting order's limit price (Rule 3).

- **SMP check**: Per candidate resting order. Detection field selected by `smpKey` (`ACCOUNT` reads `accountId`, `FIRM` reads `firmId`). When `SMP = NONE`, the branch is never taken.

- **Collar check**: Per fill, not per order. Reference determined by `collarReference` with fallback chain: `LAST_TRADE` -> `BEST_OPPOSITE` -> `REJECT`.

- **Crossed-book guard**: After every `submit()`, verifies `bids.bestPrice() < asks.bestPrice()` (or either side empty). Throws `IllegalStateException` on violation.

- **`resultList`**: Pre-allocated `ArrayList` cleared at start of each `submit()`. Callers must consume before next `submit()` call.

### 5.2 OrderBook

Wraps `SortedLongKeyMap<ArrayDeque<OrderEntry>>` for one side of the book (bids or asks).

```java
public final class OrderBook {

    private final SortedLongKeyMap<ArrayDeque<OrderEntry>> levels;
    private final ArrayDequePool<OrderEntry> dequePool;
    private final boolean invertedKeys;  // true for bids (Long.MAX_VALUE - price)

    public OrderBook(int maxLevels, ArrayDequePool<OrderEntry> dequePool, boolean invertedKeys) {
        this.levels = new SortedLongKeyMap<>(maxLevels);
        this.dequePool = dequePool;
        this.invertedKeys = invertedKeys;
    }

    /** Inserts an order at the tail of its price level. Claims a deque from pool if new level. */
    public void insert(OrderEntry entry) { ... }

    /** Removes a specific order by orderId. Returns the deque to pool if level empties. */
    public OrderEntry remove(long orderId, long price) { ... }

    /** Returns the best price (highest bid or lowest ask), or Long.MIN_VALUE if empty. */
    public long bestPrice() { ... }

    /** Returns true if the book has no resting orders. */
    public boolean isEmpty() { ... }

    /** Iterates levels in price-priority order (best first) for sweep traversal. */
    public void forEachLevel(LongObjConsumer<ArrayDeque<OrderEntry>> consumer) { ... }

    /** Iterates up to 'depth' levels for BookChanged snapshot. */
    public void depthSnapshot(int depth, long[] prices, long[] quantities) { ... }

    /** Returns the total number of resting orders across all levels. */
    public int orderCount() { ... }
}
```

**Key design notes:**

- **Bid key inversion**: `Long.MAX_VALUE - price` makes the natural ascending key order of `SortedLongKeyMap` produce descending price order. Prices are assumed non-negative (pre-trade validation rejects `price <= 0`).
- **Empty-level cleanup**: When an `ArrayDeque` becomes empty after the last order is consumed/cancelled, the `SortedLongKeyMap` entry is removed immediately and the `ArrayDeque` is returned to the pool. No tombstones.
- **`depthSnapshot()`**: O(depth) traversal for BookChanged event production. Cache-friendly sequential iteration over the `SortedLongKeyMap` arrays.

### 5.3 SortedLongKeyMap (from market-api)

Already defined in `market-api` module design. Used by both `OrderBook` (bid/ask price levels) and `StopList` (stop price levels). Key properties:

- Pre-allocated parallel arrays (`long[]` keys, `V[]` values)
- Binary-search insert: O(log N) lookup, O(N) insert/remove via `System.arraycopy`
- O(1) `firstKey()` / `lastKey()`
- Cache-line-friendly sequential iteration
- No heap allocation after construction
- N < ~500 active price levels in practice

### 5.4 StopList

Manages resting stop and stop-limit orders for a single instrument. Indexed by trigger price, checked after every fill.

```java
public final class StopList {

    // Buy stops: triggered when highPx >= stopPrice
    // key = stopPrice ascending (lowest trigger first)
    private final SortedLongKeyMap<ArrayDeque<StopEntry>> buyStopsByPrice;

    // Sell stops: triggered when lowPx <= stopPrice
    // key = Long.MAX_VALUE - stopPrice (highest trigger first as ascending key)
    private final SortedLongKeyMap<ArrayDeque<StopEntry>> sellStopsByPrice;

    // O(1) cancel lookup
    private final LongHashMap<StopEntry> stopIndex;

    private final StopEntryPool entryPool;
    private final ArrayDequePool<StopEntry> dequePool;
    private final int cascadeDepthLimit;

    public StopList(int maxLevels, StopEntryPool entryPool,
                    ArrayDequePool<StopEntry> dequePool, int cascadeDepthLimit) { ... }

    /** Adds a stop or stop-limit order. */
    public void add(StopEntry entry) { ... }

    /** Removes a stop order by orderId. Returns the StopEntry, or null. */
    public StopEntry remove(long orderId) { ... }

    /**
     * Checks for triggered stops after a sweep.
     *
     * Buy stops: all entries with stopPrice <= highPx.
     * Sell stops: all entries with stopPrice >= lowPx.
     *
     * Returns triggered entries in price-then-time priority order.
     * Buy: ascending stopPrice, FIFO within level.
     * Sell: descending stopPrice, FIFO within level.
     */
    public List<StopEntry> checkTriggers(long highPx, long lowPx) { ... }

    /** Returns count of stops in TRIGGERED_PENDING state (Topology B/C diagnostic). */
    public int getTriggeredPendingCount() { ... }

    /** Returns count of stops deferred by cascade depth limit. */
    public int getDeferredStopCount() { ... }

    public boolean isEmpty() { ... }
    public int size() { ... }
}
```

**Trigger conditions:**

| Side | Condition | Index query |
|------|-----------|-------------|
| Buy stop | `highPx >= stopPrice` | All entries with key `<= highPx` in `buyStopsByPrice` |
| Sell stop | `lowPx <= stopPrice` | All entries with key `<= Long.MAX_VALUE - lowPx` in `sellStopsByPrice` |

**Cascade handling:**

- Triggered stops are re-submitted as synthetic `MatchingCommand`s (direct call on same thread in Topology A, via sequencer in Topology B/C).
- After each triggered stop's sweep produces fills, `checkTriggers()` is called recursively with the new sweep's `highPx`/`lowPx`.
- Cascade depth limited by `market.matching.stop-cascade-depth-limit` (default 8). Exceeded stops remain `RESTING` and trigger on next qualifying fill.

**State machine (Topology B/C):**

```
RESTING --> TRIGGERED_PENDING --> REMOVED
```

- Primary: on trigger, advance to `TRIGGERED_PENDING` and submit synthetic command to sequencer.
- Standby: on trigger, advance to `TRIGGERED_PENDING` but do NOT submit.
- On synthetic command applied from log: advance to `REMOVED`.
- On failover (new primary): submit synthetic commands for all `TRIGGERED_PENDING` stops.

### 5.5 InstrumentProcessor

The single-threaded owner of all mutable state for one or more instruments. Central orchestration point on the matching thread.

```java
public final class InstrumentProcessor {

    // Per-instrument state (indexed by instrumentId)
    private final OrderManager orderManager;
    private final ClobMatchingEngine matchingEngine;
    private final StopList stopList;
    private final BookChangedBufferPool bookChangedPool;

    // Feature 016 state
    private final InstrumentStateStore stateStore;
    private final AuctionManager auctionManager;
    private final CircuitBreakerMonitor cbMonitor;       // null if CB disabled
    private final PostCloseManager postCloseManager;     // null if POST_CLOSE disabled
    private final ClosingPriceStore closingPriceStore;
    private final PostCloseMode postCloseMode;
    private       boolean circuitBreakerPendingTransition;
    private       long    collectionTimerDeadlineNanos;

    // Outbound transports (injected by market-app)
    private final Transport<?, MatchingEvent> sessionTransport;  // per-session SPSC
    private final Transport<?, ?> marketDataTransport;           // off-path
    private final Transport<?, ?> auditTransport;                // off-path

    // Lease (Topology B/C)
    private final LeaseHolder leaseHolder;

    // Pre-allocated event instances (reused per command)
    private final MutableMatchingEvent eventTemplate;
    private final MutableBookChanged bookChangedTemplate;
    private final MutablePriceReference priceRefTemplate;
    private final MutableMatchingCommand syntheticCommand;

    // Sequence tracking
    volatile long lastAppliedSeqNo;  // volatile for StandbyLagMonitor reads
    private long previousBestBid;
    private long previousBestAsk;

    // Snapshot trigger (written by SnapshotScheduler; read and cleared by matching thread)
    volatile boolean snapshotRequested;

    // Deferred state transition during book-frozen phases
    private TradingState pendingStateTransition;  // null if none

    /**
     * Process a single sequenced command.
     *
     * 1. Skip if seqNo <= lastAppliedSeqNo (idempotency guard).
     * 2. Decode command payload.
     * 3. If commandType == StateTransition (5): handleStateTransition().
     * 4. If commandType == KILL_SWITCH_*: delegate to OrderManager kill-switch methods.
     * 5. Otherwise: pre-order state guard (check stateStore); dispatch to OrderManager.
     * 6. OrderManager delegates to ClobMatchingEngine.submit().
     * 7. Route resulting MatchingEvents to per-session SPSC queues.
     * 8. Check StopList.checkTriggers(highPx, lowPx) if fills occurred.
     * 9. Circuit breaker check after sweep completes (if cbMonitor != null and CONTINUOUS).
     * 10. Process triggered stops (cascade loop).
     * 11. Emit BookChanged if best bid/ask changed.
     * 12. Emit PriceReference if best bid/ask changed.
     * 13. Poll snapshotRequested flag.
     * 14. Update lastAppliedSeqNo.
     */
    public void processCommand(long seqNo, MatchingCommand command) { ... }

    /**
     * Handles a StateTransition command. Validates the new state is legal from current state.
     * If the book is frozen (bookFrozen()), stores the target in pendingStateTransition instead.
     * After uncrossing completes, applies pendingStateTransition before processing further commands.
     */
    private void handleStateTransition(TradingState target, AuctionSubPhase subPhase) { ... }

    /**
     * Emits BookChanged and PriceReference events if the best bid or best ask
     * has changed since the last emission.
     */
    private void emitBookChangedIfNeeded() { ... }

    /**
     * Routes a MatchingEvent to the correct per-session SPSC queue.
     * Uses orderId upper 16 bits to derive sessionId.
     * In standby mode (lease not held), events are discarded.
     */
    private void routeEvent(MatchingEvent event) { ... }

    /**
     * Emits a KillSwitchAck event (eventType=5) to all session SPSC queues.
     * scope in execType field; targetId in orderId field.
     */
    private void emitKillSwitchAckEvent(int scope, long targetId, int cancelledCount, long commandSeqNo) { ... }

    /**
     * Called at the end of each command-loop iteration by the matching thread.
     * Writes snapshot if snapshotRequested is set (volatile read; clears flag then calls SnapshotWriter).
     */
    void pollSnapshotRequest() { ... }
}
```

**Command processing flow:**

```
SequencedCommand
    |
    v
InstrumentProcessor.processCommand(seqNo, command)
    |
    +-- idempotency guard (seqNo <= lastAppliedSeqNo? skip)
    |
    +-- commandType == StateTransition (5)?
    |       handleStateTransition(target, subPhase)
    |       → InstrumentStateStore.transition() or pendingStateTransition
    |       → AuctionManager.runAuction() for auction states
    |       → StopList.checkTriggers(auctionPrice, auctionPrice) post-uncross
    |       → emitPhaseChange()
    |
    +-- commandType == KILL_SWITCH_SESSION/FIRM/ACCOUNT?
    |       OrderManager.cancelAllForSession/Firm/Account()
    |       emitKillSwitchRfqEvent()
    |
    +-- pre-order state guard (bookFrozen? reject. orderType not permitted? reject.)
    |
    +-- OrderManager.process(command)
    |       |
    |       +-- NEW_ORDER: claim OrderState from pool
    |       |   +-- Stop/StopLimit? --> StopList.add()
    |       |   |   emit ExecType=New
    |       |   +-- IOC? --> ClobMatchingEngine.submit() then cancel residual
    |       |   +-- FOK? --> computeFillableQty() then conditional submit()
    |       |   +-- Limit/Market? --> ClobMatchingEngine.submit()
    |       |
    |       +-- CANCEL: find in OrderBook or StopList; remove; emit Cancelled
    |       +-- CANCEL_REPLACE: remove old, re-insert with new params
    |       +-- CANCEL_ALL: iterate session-to-order index; cancel each
    |
    +-- for each MatchingEvent: routeEvent()
    |
    +-- if fills occurred:
    |       CircuitBreakerMonitor.checkFill() [if cbMonitor != null and CONTINUOUS]
    |       StopList.checkTriggers(sweepHighPx, sweepLowPx)
    |       for each triggered stop:
    |           emit ExecType=New (trigger report)
    |           create synthetic MatchingCommand
    |           ClobMatchingEngine.submit() [Topology A: direct]
    |           routeEvent() for each resulting fill
    |           recurse checkTriggers with new highPx/lowPx
    |
    +-- POST_CLOSE guard: if state==POST_CLOSE and commandType==NEW_ORDER:
    |       PostCloseManager.validateOrder()
    |
    +-- emitBookChangedIfNeeded()
    +-- pollSnapshotRequest()
    +-- update lastAppliedSeqNo
```

### 5.6 MdSbeInstrumentRouter

Receives `SequencedCommand` frames from the transport (tailing the sequencer log in Topology B/C or draining the MPSC queue in Topology A). Strips the 8-byte sequence header and routes the command payload to the appropriate handler.

```java
public final class MdSbeInstrumentRouter {

    private final InstrumentProcessor[] processors;  // indexed by instrumentId % poolSize
    private final AdminCommandProcessor adminCommandProcessor;  // singleton
    private final int poolSize;

    public MdSbeInstrumentRouter(InstrumentProcessor[] processors,
                            AdminCommandProcessor adminCommandProcessor) { ... }

    /**
     * Routes a sequenced command frame.
     *
     * Dispatch rules (evaluated in order):
     * 1. If the SBE templateId in the frame header == 7 (AdminCommand):
     *    route to adminCommandProcessor (all admin commands).
     * 2. If commandType == CANCEL_ALL (4) or KILL_SWITCH_SESSION (6) or
     *    KILL_SWITCH_FIRM (7) or KILL_SWITCH_ACCOUNT (8):
     *    fan out to all InstrumentProcessors.
     * 3. If commandType == StateTransition (5):
     *    route to specific InstrumentProcessor or all if instrumentId == -1.
     * 4. Otherwise: route to processors[instrumentId % poolSize].
     *
     * Canonical commandType allocation (java-conventions.md Appendix):
     * 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll, 5=StateTransition,
     * 6=KillSwitchSession, 7=KillSwitchFirm, 8=KillSwitchAccount.
     * AdminCommand frames arrive with templateId=7 in the SBE header — they are
     * distinguished by header templateId, not by commandType field.
     * Admin commands are routed to AdminCommandProcessor (which runs on thread 0
     * by convention; MdSbeInstrumentRouter ensures this by always calling it on the
     * thread that reads the sequencer log for shard 0, or via a dedicated handoff).
     */
    public void route(long seqNo, DirectBuffer frame) { ... }
}
```

**Dispatch table summary:**

| Frame type | Discriminator | Destination |
|-----------|---------------|-------------|
| `AdminCommand` (templateId=7) | SBE header templateId | `AdminCommandProcessor` (singleton, thread 0) |
| `MatchingCommand` CANCEL_ALL (commandType=4) | commandType field | All `InstrumentProcessor` instances (fan-out) |
| `MatchingCommand` StateTransition (commandType=5) | commandType field | Specific `InstrumentProcessor` or all (when `instrumentId == -1`) |
| `MatchingCommand` KILL_SWITCH_SESSION (commandType=6) | commandType field | All `InstrumentProcessor` instances (fan-out) |
| `MatchingCommand` KILL_SWITCH_FIRM (commandType=7) | commandType field | All `InstrumentProcessor` instances (fan-out) |
| `MatchingCommand` KILL_SWITCH_ACCOUNT (commandType=8) | commandType field | All `InstrumentProcessor` instances (fan-out) |
| `MatchingCommand` other | instrumentId field | `processors[instrumentId % poolSize]` |

Canonical commandType allocation (5=StateTransition, 6=KillSwitchSession, 7=KillSwitchFirm, 8=KillSwitchAccount) ensures there is no collision within the MatchingCommand schema. AdminCommand frames use a separate SBE templateId=7 and are distinguished at the header level before commandType is read.

### 5.7 OrderManager

Maintains order lifecycle state and orchestrates matching. Owns the `OrderStatePool` and three session/firm/account-to-order indexes.

```java
public final class OrderManager {

    private final LongHashMap<OrderState> orderStates;      // orderId -> OrderState
    private final IntHashMap<LongArrayList> sessionOrders;  // sessionId -> [orderId]
    private final IntHashMap<LongArrayList> firmOrders;     // firmId    -> [orderId] (Feature 020/021)
    private final IntHashMap<LongArrayList> accountOrders;  // accountId -> [orderId] (Feature 020/021)
    private final OrderStatePool statePool;
    private final PoolExhaustionPolicy poolExhaustionPolicy;

    static final int ALL_SESSIONS_SENTINEL = -1;  // Feature 016: cancelAll all sessions

    /**
     * Processes a command through the order lifecycle.
     *
     * NEW_ORDER:
     *   1. Claim OrderState from pool (reject/throw on exhaustion)
     *   2. Initialize state: WORKING, leavesQty=qty, cumQty=0, firmId, accountId
     *   3. Add to sessionOrders, firmOrders, accountOrders indexes
     *   4. Emit ExecType=New (unless REJECT_IF_EMPTY path)
     *   5. Delegate to MatchingEngine.submit() for matching
     *   6. Handle IOC residual cancellation
     *   7. Handle FOK dry-run + conditional execution
     *   8. For Stop/StopLimit: add to StopList instead of submitting
     *
     * CANCEL: lookup -> remove from book/stop list -> emit Cancelled -> return to pool
     * CANCEL_REPLACE: lookup -> apply priority rules -> re-insert
     * CANCEL_ALL (sessionId): iterate sessionOrders[sessionId] -> cancel each
     * CANCEL_ALL (ALL_SESSIONS_SENTINEL): iterate all orderStates -> cancel each (POST_CLOSE wind-down)
     */
    public List<MatchingEvent> process(MatchingCommand command, ClobMatchingEngine engine) { ... }

    /**
     * Cancel all orders for sessionId. Emits ExecType=Cancelled with Text="Kill switch" per order.
     * Used by Feature 020 kill-switch and Feature 008 cancel-on-disconnect.
     */
    void cancelAllForSession(int sessionId, Consumer<MatchingEvent> eventSink) { ... }

    /**
     * Cancel all orders for firmId across all sessions.
     */
    void cancelAllForFirm(int firmId, Consumer<MatchingEvent> eventSink) { ... }

    /**
     * Cancel all orders for accountId across all sessions.
     */
    void cancelAllForAccount(int accountId, Consumer<MatchingEvent> eventSink) { ... }
}
```

**Index maintenance:**

On `NEW_ORDER`, populate all three indexes:
```java
sessionOrders.computeIfAbsent(sessionId, k -> new LongArrayList()).add(orderId);
firmOrders.computeIfAbsent(firmId, k -> new LongArrayList()).add(orderId);
if (accountId != 0) {
    accountOrders.computeIfAbsent(accountId, k -> new LongArrayList()).add(orderId);
}
```

On order completion (cancelled, filled, rejected), remove from all three indexes. `firmId` and `accountId` are retrieved from `OrderState` (which stores them at `NEW_ORDER` time).

**Pool management:**

```java
public final class OrderStatePool {

    private final OrderState[] pool;
    private int freeHead;  // index of next free slot

    public OrderStatePool(int capacity) {
        pool = new OrderState[capacity];
        for (int i = 0; i < capacity; i++) {
            pool[i] = new OrderState();
        }
        freeHead = 0;
    }

    /** Claims an OrderState from the pool. Returns null if exhausted. */
    public OrderState claim() {
        if (freeHead >= pool.length) return null;
        OrderState state = pool[freeHead++];
        state.reset();
        return state;
    }

    /** Returns an OrderState to the pool. */
    public void release(OrderState state) {
        pool[--freeHead] = state;
    }
}
```

### 5.8 OrderState

Minimal per-order lifecycle record maintained by the matching layer. Extended with `firmId` and `accountId` fields (Feature 020) for kill-switch index maintenance at order termination time.

```java
public final class OrderState {

    private long orderId;
    private int sessionId;
    private int side;            // Side.wireValue()
    private int orderType;       // OrderType.wireValue()
    private long leavesQty;
    private long cumQty;
    private int status;          // 0=WORKING, 1=FILLED, 2=CANCELLED
    private int firmId;          // Feature 020: for firmOrders index
    private int accountId;       // Feature 020: for accountOrders index

    // Feature 023 — Iceberg / Hidden Orders
    private long displayQty;         // configured clip size; 0 = non-iceberg
    private long hiddenQty;          // current hidden reserve; decremented on each refill
    private boolean isIceberg;       // true when displayQty > 0 (set on reset())
    private boolean pendingRefill;   // DISPLAY_FIRST mode only: clip consumed, refill deferred
    private OrderEntry pendingRefillEntry; // holds the OrderEntry during DISPLAY_FIRST pending window; null otherwise

    public static final int WORKING = 0;
    public static final int FILLED = 1;
    public static final int CANCELLED = 2;

    /** Resets all fields for pool reuse. Must clear all iceberg fields (displayQty, hiddenQty, isIceberg, pendingRefill, pendingRefillEntry). */
    public void reset() { ... }

    // Accessors and mutators ...
}
```

**Byte footprint:** Approximately 152–160 bytes on the JVM heap (nine scalar fields × 8 bytes + two int32 fields + three iceberg long/boolean fields (~25 bytes padded to ~32) + one object reference (8 bytes) + 16 bytes object header + alignment padding). Use this figure for heap sizing via `order-state-pool-size × 160 bytes + overhead`. (Previously ~128–136 bytes before Feature 023 iceberg fields were added.)

### 5.9 OrderEntry

Value object representing a resting order in the `OrderBook`. Pooled by `OrderEntryPool`.

```java
public final class OrderEntry {

    private long orderId;
    private long price;          // fixed-point × 10⁹
    private long quantity;       // current resting quantity
    private long entryNanos;     // monotonic nanosecond timestamp for FIFO priority
    private int accountId;       // for SMP detection
    private int firmId;          // for firm-level SMP detection
    private long displayQty;     // iceberg display clip; 0 = non-iceberg
    private long minQty;         // minimum fill quantity; 0 = not specified

    public void reset() { ... }

    // Accessors and mutators ...
}
```

### 5.10 StopEntry

Value object representing a resting stop or stop-limit order in the `StopList`. Pooled by `StopEntryPool`.

```java
public final class StopEntry {

    private long orderId;
    private long stopPrice;      // trigger price (fixed-point × 10⁹)
    private int orderType;       // STOP (4) or STOP_LIMIT (5)
    private long limitPrice;     // for StopLimit: limit price after conversion
    private int side;            // 0=Buy, 1=Sell
    private long quantity;       // full total quantity (displayed + hidden for iceberg stop-limits)
    private int accountId;       // carried into synthetic command for SMP
    private int firmId;          // carried into synthetic command for SMP
    private int sessionId;       // for routing synthetic events
    private int state;           // RESTING=0, TRIGGERED_PENDING=1, REMOVED=2
    private long entryNanos;     // tiebreaker within a price level
    private long displayQty;     // Feature 023: iceberg display clip; 0 = non-iceberg stop-limit

    public static final int RESTING = 0;
    public static final int TRIGGERED_PENDING = 1;
    public static final int REMOVED = 2;

    /** Resets all fields for pool reuse. Must clear displayQty. */
    public void reset() { ... }

    // Accessors and mutators ...
}
```

**Iceberg note (Feature 023):** When a stop-limit order is submitted with `displayQuantity > 0`, `StopEntry.displayQty` carries the display clip forward while the order rests in the stop list. Iceberg semantics do not apply while the order is in the stop list — the full `quantity` rests there. When `StopList.checkTriggers()` fires the stop, `OrderManager.triggerStop()` constructs a synthetic `MutableMatchingCommand` with `quantity = stopEntry.quantity` and `displayQuantity = stopEntry.displayQty`. The normal `OrderManager.processNewOrder()` path then initialises the iceberg `OrderState` fields as it would for any iceberg limit order.

### 5.11 MatchingThreadPool

Creates and manages the fixed-size pool of matching threads. Each thread runs an event loop that drains commands from its assigned transport.

```java
public final class MatchingThreadPool {

    private final Thread[] threads;
    private final InstrumentProcessor[] processors;
    private final int poolSize;

    public MatchingThreadPool(int poolSize, InstrumentProcessor[] processors) {
        this.poolSize = poolSize;
        this.processors = processors;
        this.threads = new Thread[poolSize];
    }

    /** Starts all matching threads. Each thread runs its InstrumentProcessor event loop. */
    public void start() {
        for (int i = 0; i < poolSize; i++) {
            threads[i] = new Thread(processors[i]::run, "matching-" + i);
            threads[i].setDaemon(false);
            threads[i].start();
        }
    }

    /** Signals all threads to drain and stop. Blocks until all threads exit. */
    public void shutdown() { ... }
}
```

**Instrument assignment:** `instrumentId % poolSize` determines which thread owns the instrument. This is static and determined at startup. Each thread may own multiple instruments.

### 5.12 MutableMatchingCommand

Mutable POJO implementing the `MatchingCommand` interface from `market-api`. Used for:
1. Synthetic commands when a stop order triggers (reuses the same `orderId`)
2. In-process transport (Topology A) where no SBE encoding is needed

```java
public final class MutableMatchingCommand implements MatchingCommand {

    private int commandType;
    private int sessionId;
    private int instrumentId;
    private long orderId;
    private int side;
    private int orderType;
    private int accountId;
    private int firmId;
    private long price;
    private long stopPrice;
    private long quantity;
    private long displayQuantity;
    private long minQuantity;

    // All fields have getters (implementing MatchingCommand) and setters.

    /** Populates from a StopEntry for triggered stop conversion. */
    public void fromStopEntry(StopEntry entry) {
        this.commandType = CommandType.NEW_ORDER.wireValue();
        this.orderId = entry.orderId();
        this.sessionId = entry.sessionId();
        this.side = entry.side();
        this.accountId = entry.accountId();
        this.firmId = entry.firmId();
        this.quantity = entry.quantity();
        this.displayQuantity = entry.displayQty();  // Feature 023: propagate iceberg clip
        if (entry.orderType() == OrderType.STOP.wireValue()) {
            this.orderType = OrderType.MARKET.wireValue();
            this.price = 0;
            this.displayQuantity = 0;  // Market orders cannot be iceberg (ICE-03)
        } else {  // STOP_LIMIT
            this.orderType = OrderType.LIMIT.wireValue();
            this.price = entry.limitPrice();
        }
        this.stopPrice = 0;
    }
}
```

### 5.13 MutableMatchingEvent

Pre-allocated mutable POJO implementing `MatchingEvent`. One instance per `InstrumentProcessor`, reused for each event produced.

```java
public final class MutableMatchingEvent implements MatchingEvent {

    private int eventType;
    private long orderId;
    private int execType;
    private long fillPrice;
    private long fillQuantity;
    private long leavesQuantity;
    private long cumulativeQuantity;

    // Getters (implementing MatchingEvent) and setters.

    /** Populates a fill event. */
    public void setFill(long orderId, int execType, long fillPx, long fillQty,
                        long leavesQty, long cumQty) { ... }

    /** Populates a status event (New, Cancelled, Rejected, Replace). */
    public void setStatus(long orderId, int execType, long leavesQty, long cumQty) { ... }
}
```

### 5.14 BookChangedBuffer and BookChangedBufferPool

`BookChangedBuffer` is a standalone class (not a subclass of Agrona `UnsafeBuffer`) that wraps a pre-allocated Agrona `UnsafeBuffer` (which implements `DirectBuffer`) and exposes the `BookChanged` interface. The internal `UnsafeBuffer` holds the variable-size payload (`8 + bidLevelCount * 16 + askLevelCount * 16` bytes) written by the matching thread using the SBE-encoded `BookChanged` layout.

```java
public final class BookChangedBuffer implements BookChanged {

    private final UnsafeBuffer buffer;  // Agrona DirectBuffer wrapping a pre-allocated byte[]
    private int instrumentId;
    private int bidLevelCount;
    private int askLevelCount;

    /**
     * @param maxDepth maximum number of price levels per side; determines buffer capacity
     */
    public BookChangedBuffer(int maxDepth) {
        // Allocate: 8 (header) + maxDepth * 2 sides * 16 (price + qty) bytes
        int capacity = 8 + maxDepth * 32;
        this.buffer = new UnsafeBuffer(new byte[capacity]);
    }

    /** Populates this buffer from the current order book depth snapshot. */
    public void populate(int instrumentId,
                         long[] bidPrices, long[] bidQtys, int bidCount,
                         long[] askPrices, long[] askQtys, int askCount) { ... }

    @Override public int instrumentId()        { return instrumentId; }
    @Override public int bidLevelCount()       { return bidLevelCount; }
    @Override public int askLevelCount()       { return askLevelCount; }
    @Override public long bidPrice(int level)  { ... }
    @Override public long bidQuantity(int level) { ... }
    @Override public long askPrice(int level)  { ... }
    @Override public long askQuantity(int level) { ... }
}
```

**Key design notes:**

- `BookChangedBuffer` **implements `BookChanged`** directly so that `BookChangeConsumer` in `market-marketdata` can consume it through the `BookChanged` interface without knowing the concrete type.
- The wrapped `UnsafeBuffer` is backed by a heap `byte[]` allocated once at construction. No off-heap memory is used.
- `BookChangedBufferPool` holds a per-instrument `SpscArrayQueue<BookChangedBuffer>` of pre-populated instances. The matching thread claims a buffer from the pool, calls `populate()`, and enqueues it to the market-data consumer. The consumer returns the buffer to the pool after reading. This round-trip is what keeps the hot path allocation-free.
- The relationship: `BookChangedBuffer` owns one `UnsafeBuffer` as a field; it does not extend `UnsafeBuffer` (Agrona `UnsafeBuffer` is not designed for subclassing).

---

### 5.15 Auction Classes (Feature 016)

#### InstrumentStateStore

```java
public class InstrumentStateStore {

    InstrumentStateStore(int instrumentId, TradingState initialState)

    TradingState getState()
    AuctionSubPhase getSubPhase()
    int getIntradayAuctionCount()

    /**
     * Transition to new state; validate the transition is legal.
     * If illegal, logs WARN and no-ops (instrument remains in current state).
     * Called by InstrumentProcessor (via StateTransition command) and AdminCommandProcessor
     * (via sequenced admin commands from Feature 021).
     */
    void transition(TradingState newState, AuctionSubPhase subPhase)

    /**
     * Public mutation entry point for AdminCommandProcessor.
     * Validates the transition against the allowed table (Rule AD-13).
     */
    void transition(int instrumentId, TradingState targetState)

    /** Increment intraday auction count; called when an intraday auction begins. */
    void incrementIntradayAuctionCount()

    /** Reset daily counters; called at CLOSED -> PRE_OPEN transition. */
    void resetDailyCounters()
}
```

**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread only). `AdminCommandProcessor` is always called on thread 0 (the admin-routing thread), which is the same constraint that governs all other matching-layer state. No synchronisation is required.

#### AuctionManager

```java
public class AuctionManager {

    AuctionManager(
        AuctionStrategy strategy,
        ClosingPriceStore closingPriceStore,
        int instrumentId
    )

    /**
     * Execute the uncrossing. Called by InstrumentProcessor after the state transitions
     * to OPENING_AUCTION, CLOSING_AUCTION, or INTRADAY_AUCTION(UNCROSSING).
     *
     * Steps:
     *   1. Call strategy.uncross(bids, asks, referencePrice)
     *   2. If hasCrossing: for each AuctionFill, synthesise a MatchingCommand(CANCEL_REPLACE)
     *      with quantity=fillQty and price=auctionPrice and submit to engine (produces fill events)
     *   3. If auctionType == CLOSING: record auctionPrice in ClosingPriceStore
     *   4. If hasCrossing: record auctionPrice as lastTradePx in ClobMatchingEngine
     *   5. Produce BookChanged event (book state changed by fills)
     *   6. Produce PhaseChange event (eventType=4) for market data layer
     *   7. Return auction price (0 if no crossing) for stop trigger evaluation
     */
    long runAuction(
        AuctionType auctionType,       // OPENING, INTRADAY, CLOSING
        OrderBook bids,
        OrderBook asks,
        ClobMatchingEngine engine,
        long referencePrice,
        List<MatchingEvent> outEvents  // pre-allocated list; appended by fills
    )
}

public enum AuctionType { OPENING, INTRADAY, CLOSING }
```

**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread)
**Allocation note:** `AuctionResult` is allocated by the strategy on each `runAuction()` call. Auctions are infrequent; they are not on the per-order hot path.

#### MaxVolumeAuctionStrategy

```java
public class MaxVolumeAuctionStrategy implements AuctionStrategy {

    /**
     * Algorithm:
     *   1. Build a price ladder spanning from bestBid down to bestAsk.
     *   2. For each candidate price P: executableVolume(P) = min(cumBuyVolumeAtOrAbove(P), cumSellVolumeAtOrBelow(P))
     *   3. Select maxVolume = max over all P of executableVolume(P)
     *   4. Among candidates with executableVolume == maxVolume:
     *      a. Minimum surplus: |cumBuy - cumSell| at that price
     *      b. If tied: closest to referencePrice
     *      c. If still tied: higher price (buy-side bias)
     *   5. Produce fill set in FIFO (price-time) order at the selected price
     */
    @Override
    public AuctionResult uncross(OrderBook bids, OrderBook asks, long referencePrice) { ... }
}
```

**State:** Stateless; can be shared across instrument partitions.

#### MaxVolumeMidpointAuctionStrategy

```java
public class MaxVolumeMidpointAuctionStrategy implements AuctionStrategy {

    /**
     * Same volume maximization as MaxVolumeAuctionStrategy.
     * Tie-breaking: midpoint of the contiguous range of prices that all yield
     * the same maximum executable volume. No reference price needed.
     */
    @Override
    public AuctionResult uncross(OrderBook bids, OrderBook asks, long referencePrice) { ... }
}
```

**State:** Stateless.

#### CircuitBreakerMonitor

```java
public class CircuitBreakerMonitor {

    CircuitBreakerMonitor(
        CircuitBreakerReference referenceType,
        int thresholdBps,
        int cooldownSeconds,
        int maxIntradayAuctions        // 0 = unlimited
    )

    /**
     * Evaluate circuit breaker after a fill sweep.
     * Returns true if the instrument should transition to INTRADAY_AUCTION.
     */
    boolean checkFill(long fillPrice, long referencePrice,
                      int intradayAuctionCount, long lastAuctionEndNanos)

    /** Notify the monitor that an intraday auction completed. */
    void onAuctionCompleted(long completionNanos)

    /** Update the reference price (called after auction price established or after fill). */
    void updateReferencePrice(long price)

    /** True when the daily intraday cap is reached. */
    boolean isCapReached(int intradayAuctionCount)
}
```

**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread only)

#### PostCloseManager

```java
public class PostCloseManager {

    PostCloseManager(ClosingPriceStore closingPriceStore)

    /**
     * Validate an inbound order command against POST_CLOSE rules.
     * Returns true if the order should proceed to OrderManager;
     * false if it was rejected (rejection event already placed in outEvents).
     */
    boolean validateOrder(
        MatchingCommand command,
        int instrumentId,
        PostCloseMode mode,
        List<MatchingEvent> outEvents
    )
}
```

**Logic:** Reads `ClosingPriceStore.getClosingPrice(instrumentId)`. If `mode == TRADE_AT_LAST` and `command.price() != closingPrice`: produce `ExecType=REJECTED`, `OrdRejReason=2`, `Text="POST_CLOSE: only closing price accepted"` and return false. If `mode == NO_ENTRY`: produce rejection for all order types and return false.

#### ClosingPriceStore

```java
public class ClosingPriceStore {

    ClosingPriceStore(int maxInstruments)   // pre-allocates long[] of size maxInstruments

    void setClosingPrice(int instrumentId, long price)
    long getClosingPrice(int instrumentId)  // returns 0 if none recorded today
    void resetAll()                         // called at start of each trading day
}
```

**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread). Shared across all `InstrumentProcessor`s in the JVM — each instrument's slot is written only by its owning matching thread, so no synchronisation is needed.

---

### 5.16 AdminCommandProcessor (Feature 021)

Applies sequenced admin commands arriving via `MdSbeInstrumentRouter` on the matching thread. Always called on thread 0 (the admin-routing thread) by convention.

```java
public class AdminCommandProcessor {

    AdminCommandProcessor(
        InstrumentStateStore[] stateStores,  // one per instrument
        OrderManager orderManager,           // for kill-switch bulk cancel
        Consumer<MatchingEvent> eventSink    // for emitting cancel events
    )

    /**
     * Apply an admin command.
     *
     * State-transition commands: HALT_INSTRUMENT, RESUME_INSTRUMENT,
     *   RESUME_INSTRUMENT_AUCTION, SUSPEND_INSTRUMENT, UNSUSPEND_INSTRUMENT,
     *   TRIGGER_INTRADAY_AUCTION → InstrumentStateStore.transition()
     *
     * Kill-switch commands: KILL_SWITCH_SESSION, KILL_SWITCH_FIRM, KILL_SWITCH_ACCOUNT
     *   → OrderManager.cancelAllForSession/Firm/Account()
     *   → emitKillSwitchRfqEvent()
     *
     * Invalid state transitions: log WARN, no-op. AdminResponse(OK) was already returned
     *   by the sequencer (sequencer-level ack); the matching layer does not return responses
     *   for sequenced admin commands.
     */
    void process(AdminCommand command) { ... }
}
```

**Module:** `market-matching`
**Thread safety:** Single-threaded. Called exclusively from the matching thread designated as the admin thread (thread 0 by convention in `MdSbeInstrumentRouter`). This ensures `InstrumentStateStore` mutations are always single-threaded. The new `firmOrders` and `accountOrders` indexes in `OrderManager` follow the same single-writer constraint as `sessionOrders`.

---

### 5.17 Persistence Classes (Topology B/C)

#### EventLogWriter

```java
public final class EventLogWriter {

    private final boolean enabled;  // false in Topology A

    /** Appends a MatchingEvent to Chronicle Queue. No-op if disabled. */
    public void append(MatchingEvent event) { ... }
}
```

T-0404: `EventLogWriter` is also the `CommandEventStamp`: each record ends with the command that
wrote it and its index within the command (0 and -1 for a record no command counts), so that
recovery can write what a command logged before a stop did not (`scanTail`, `recoverCommand`,
`appendFence`; see the cross-cutting persistence design §4). A test hook, `failAfterAppends`, stops
the log after a number of appends with an `Error` (`SimulatedStop`).

```java
// (no further members)
```

#### WatermarkStore

```java
public final class WatermarkStore {

    private final Path watermarkFile;

    /** Reads the last processed sequencer-log position from disk. Returns 0 if file absent. */
    public long read() { ... }

    /** Writes the given position to disk (atomic rename). */
    public void write(long position) { ... }
}
```

#### SnapshotWriter

```java
public final class SnapshotWriter {

    /**
     * Serialises OrderBook + StopList for a single instrument.
     *
     * File format: snapshot-{instrumentId}-{logPosition}.bin
     * Header: instrumentId (4 bytes) + version (2 bytes) + logPosition (8 bytes)
     *
     * Order book section (per resting OrderEntry):
     *   orderId      (8 bytes, int64)
     *   price        (8 bytes, int64)
     *   qty          (8 bytes, int64)   -- displayed clip
     *   entryNanos   (8 bytes, int64)
     *   displayQty   (8 bytes, int64)   -- Feature 023: 0 for non-iceberg
     *   hiddenQty    (8 bytes, int64)   -- Feature 023: from OrderState; 0 for non-iceberg
     *   accountId    (4 bytes, int32)
     *   firmId       (4 bytes, int32)
     *   minQty       (8 bytes, int64)   -- Feature 024: 0 for no minimum
     *
     * Stop list section (per StopEntry):
     *   orderId      (8 bytes)
     *   stopPrice    (8 bytes)
     *   orderType    (4 bytes)
     *   limitPrice   (8 bytes)
     *   side         (4 bytes)
     *   quantity     (8 bytes)   -- full total quantity
     *   entryNanos   (8 bytes)
     *   accountId    (4 bytes)
     *   firmId       (4 bytes)
     *   sessionId    (4 bytes)
     *   displayQty   (8 bytes)   -- Feature 023: 0 for non-iceberg
     *
     * The snapshot format version field in the header must be bumped when new fields are added.
     * SnapshotLoader checks the version and handles both old and new formats during rollout,
     * treating absent iceberg fields as zero (non-iceberg).
     */
    public void write(int instrumentId, long logPosition,
                      OrderBook bids, OrderBook asks, StopList stopList) { ... }
}
```

#### SnapshotLoader

```java
public final class SnapshotLoader {

    /**
     * Scans snapshot directory, selects the file with the largest logPosition
     * for the given instrumentId. Rebuilds OrderBook and StopList from the snapshot data.
     *
     * For each resting order entry with displayQty > 0 (Feature 023), re-populates
     * OrderState.displayQty, OrderState.hiddenQty, and sets OrderState.isIceberg = true
     * so that recovered iceberg orders resume their refill behavior correctly.
     *
     * Reads the snapshot version field in the header; treats absent iceberg fields
     * (pre-Feature-023 snapshots) as zero (non-iceberg).
     *
     * Returns the logPosition recorded in the snapshot header (replay start point).
     */
    public long load(int instrumentId, OrderBook bids, OrderBook asks, StopList stopList) { ... }
}
```

#### SequencerLogReplayer

```java
public final class SequencerLogReplayer {

    /**
     * Replays the sequencer log from the given start position.
     * Skips commands with seqNo <= lastAppliedSeqNo.
     * Passes each command to MdSbeInstrumentRouter.route().
     */
    public void replay(long startPosition, MdSbeInstrumentRouter router) { ... }
}
```

### 5.18 LeaseManager Implementations

#### InMemoryLeaseManager

```java
public final class InMemoryLeaseManager implements LeaseManager {

    private final AtomicBoolean held = new AtomicBoolean(false);
    private final AtomicLong token = new AtomicLong(0);

    @Override
    public long tryAcquire() {
        if (held.compareAndSet(false, true)) {
            return token.incrementAndGet();
        }
        return -1;
    }

    @Override public void heartbeat(long fencingToken) { /* no-op */ }
    @Override public void release(long fencingToken) { held.set(false); }
    @Override public boolean isHeld() { return held.get(); }
    @Override public long currentFencingToken() { return token.get(); }
}
```

For Topology A, `InMemoryLeaseManager.tryAcquire()` is called once at startup and always succeeds. The lease is held for the lifetime of the process.

#### EtcdLeaseManager

Wraps jetcd `Client` and `Lease` API. Uses etcd TTL lease with `keepAlive` for heartbeat. The etcd revision number serves as the fencing token (monotonically increasing across all lease acquisitions). Implementation details are topology-specific and wired by `market-app`.

### 5.19 StandbyLagMonitor (Feature 012)

```java
public class StandbyLagMonitor {

    private final SequencerLogTransport sequencerLogTransport;
    private final InstrumentProcessor[] processors;
    private final long lagAlertThreshold;       // from config
    private final int lagAlertCounterSlot;      // Agrona counter
    private final int lagSequencesSlot;         // Agrona counter

    /**
     * Called periodically on a background thread (T9 or dedicated).
     * Reads the sequencer log tail position and each processor's lastAppliedSeqNo.
     * Logs WARN and increments counter if lag exceeds threshold.
     */
    public void checkLag() {
        long tailSeqNo = sequencerLogTransport.tailSequenceNo();
        for (InstrumentProcessor p : processors) {
            long lag = tailSeqNo - p.lastAppliedSeqNo;  // volatile read
            countersManager.setCounterValue(lagSequencesSlot, lag);
            if (lag > lagAlertThreshold) {
                logger.warn("Standby lag {} sequences exceeds threshold {}", lag, lagAlertThreshold);
                countersManager.incrementCounter(lagAlertCounterSlot);
            }
        }
    }
}
```

**Note on placement:** `MarketDataStandbyLagMonitor` (Feature 013) monitors the `BookChanged` stream lag and belongs in `market-marketdata`, not in `market-matching`. `StandbyLagMonitor` in this module monitors the sequencer command log lag and is distinct.

---

## 6. Configuration

All configuration properties are read by `market-app` and injected into `market-matching` classes at construction. `market-matching` never reads configuration files directly.

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `market.matching.thread-count` | int | 4 | Number of matching threads in the pool |
| `market.matching.cancel-replace-priority` | enum | `RESET_ON_ANY_CHANGE` | Cancel/replace time-priority mode |
| `market.matching.self-match-prevention` | enum | `NONE` | SMP mode |
| `market.matching.self-match-prevention-key` | enum | `ACCOUNT` | SMP detection field (`ACCOUNT` or `FIRM`) |
| `market.matching.market-order-no-liquidity` | enum | `CANCEL` | Behaviour when market order has no opposite-side liquidity |
| `market.matching.market-order-price-protection` | enum | `NONE` | Market order price protection mode |
| `market.matching.market-order-collar.reference` | enum | `LAST_TRADE` | Reference price for collar band |
| `market.matching.market-order-collar.width-bps` | int | required | Collar band width in basis points (when COLLAR active) |
| `market.matching.order-state-pool-size` | int | `max-resting-orders` (fallback 10,000) | Pre-allocated pool size for OrderState/OrderEntry/StopEntry |
| `market.matching.pool-exhaustion-policy` | enum | `REJECT` | Behaviour on pool exhaustion (`REJECT` or `THROW`) |
| `market.matching.stop-cascade-depth-limit` | int | 8 | Maximum recursive `checkTriggers` depth per original fill |
| `market.persistence.enabled` | boolean | false | Enables Chronicle Queue persistence (Topology B/C) |
| `market.persistence.snapshot-interval-seconds` | int | 300 | Interval between periodic snapshots |
| `market.persistence.snapshot-dir` | string | `./data/snapshots` | Directory for snapshot files |
| `market.persistence.watermark-file` | string | `./data/watermark` | Path to watermark metadata file |
| `market.lease.type` | enum | `IN_MEMORY` | `IN_MEMORY` (Topology A) or `ETCD` (Topology B/C) |
| `market.market-data.depth` | int | 1 | Number of price levels in BookChanged events |
| `market.schedule.pre-open-time` | String (HH:mm) | `"09:00"` | Time PRE_OPEN begins (Feature 016) |
| `market.schedule.open-time` | String (HH:mm) | `"09:30"` | Time OPENING_AUCTION or CONTINUOUS begins (Feature 016) |
| `market.schedule.auction-open` | boolean | false | Whether to run an opening auction (Feature 016) |
| `market.schedule.intraday-auction-times` | List\<String\> | empty | Scheduled intraday auction times (Feature 016) |
| `market.schedule.pre-close-time` | String (HH:mm) | `"15:50"` | Time PRE_CLOSE begins (Feature 016) |
| `market.schedule.close-time` | String (HH:mm) | `"16:00"` | Time CLOSING_AUCTION begins (Feature 016) |
| `market.schedule.post-close-mode` | PostCloseMode | `TRADE_AT_LAST` | POST_CLOSE behaviour (Feature 016) |
| `market.schedule.post-close-seconds` | int ≥ 0 | 600 | POST_CLOSE window duration (Feature 016) |
| `market.auction.strategy` | AuctionStrategyType | `MAX_VOLUME` | Global auction uncrossing strategy (Feature 016) |
| `market.auction.intraday-collection-seconds` | int ≥ 1 | 300 | Duration of intraday collection phase (Feature 016) |
| `market.circuit-breaker.enabled` | boolean | false | Whether circuit breaker is active (Feature 016) |
| `market.circuit-breaker.reference` | CircuitBreakerReference | `LAST_AUCTION` | Reference price source (Feature 016) |
| `market.circuit-breaker.threshold-bps` | int ≥ 1 | required if enabled | Volatility band half-width in basis points (Feature 016) |
| `market.circuit-breaker.cooldown-seconds` | int ≥ 0 | 60 | Cooldown after intraday auction (Feature 016) |
| `market.instruments[*].auction-strategy` | AuctionStrategyType | global default | Per-instrument override (Feature 016) |
| `market.instruments[*].max-intraday-auctions` | int ≥ 0 | 0 (unlimited) | Per-instrument daily cap (Feature 016) |
| `market.matching.iceberg-priority` | `IcebergPriorityMode` | `SAME_PRIORITY` | Display priority rule for iceberg refill (Feature 023) |
| `market.matching.iceberg-display-change-priority` | `IcebergDisplayChangePriority` | `RESET` | Priority behavior on cancel/replace that changes display qty (Feature 023) |
| `market.matching.iceberg-hidden-change-priority` | `IcebergHiddenChangePriority` | `RESET` | Priority behavior on cancel/replace that changes only the hidden reserve (Feature 023) |
| `market.matching.min-display-qty` | int (≥ 1) | `1` | Global minimum display quantity for iceberg orders (Feature 023) |
| `market.instruments[*].min-display-qty` | int (≥ 1) | (global fallback) | Per-instrument minimum display quantity override (Feature 023) |

**Configuration enums (constructor parameters, not Spring annotations):**

```java
// All defined inside market-matching; no framework dependency
public enum CancelReplacePriority { RESET_ON_ANY_CHANGE, PRESERVE_ON_DECREASE_ONLY }
public enum SelfMatchPrevention { NONE, CANCEL_AGGRESSIVE, CANCEL_RESTING, CANCEL_BOTH }
public enum SelfMatchPreventionKey { ACCOUNT, FIRM }
public enum MarketOrderNoLiquidity { CANCEL, HOLD, REJECT_IF_EMPTY }
public enum MarketOrderPriceProtection { NONE, COLLAR }
public enum CollarReference { LAST_TRADE, BEST_OPPOSITE }
public enum PoolExhaustionPolicy { REJECT, THROW }

// Feature 023 — Iceberg / Hidden Orders
public enum IcebergPriorityMode {
    /**
     * Refill clip is re-inserted at the tail of the price level immediately when the displayed
     * clip is exhausted. The refilled clip receives a new timestamp and competes equally with
     * other orders already resting at that level.
     */
    SAME_PRIORITY,
    /**
     * Refill is deferred until all other displayed orders at the same price level are consumed
     * in the current sweep. The hidden reserve therefore yields priority to every displayed order
     * at its price level, whether those orders arrived before or after the iceberg.
     */
    DISPLAY_FIRST
}

public enum IcebergDisplayChangePriority {
    /**
     * A cancel/replace that changes the display clip quantity removes the entry from its current
     * queue position and re-inserts it at the tail, losing time priority.
     */
    RESET,
    /**
     * A cancel/replace that changes only the display clip quantity updates the quantity in place;
     * queue position (and therefore time priority) is unchanged.
     */
    PRESERVE
}

public enum IcebergHiddenChangePriority {
    /**
     * A cancel/replace that changes the total quantity while leaving the display qty unchanged
     * (i.e., only the hidden reserve changes) removes the entry from its current queue position
     * and re-inserts it at the tail, losing time priority.
     */
    RESET,
    /**
     * A cancel/replace that changes only the hidden reserve updates hiddenQty in place; the
     * displayed clip's queue position (and therefore time priority) is unchanged.
     */
    PRESERVE
}
```

---

## 7. Metrics

All metrics use Agrona `CountersManager` off-heap counter slots. The matching thread writes counter values (single-writer, no synchronization). `MetricsReporter` in `market-app` reads them on a background thread (volatile-safe).

| Metric Name | Type | Description |
|-------------|------|-------------|
| `matching.fills.total` | Counter | Total number of fills produced |
| `matching.orders.new` | Counter | Total NewOrder commands processed |
| `matching.orders.cancelled` | Counter | Total orders cancelled |
| `matching.orders.rejected` | Counter | Total orders rejected |
| `matching.orders.replaced` | Counter | Total cancel/replace operations |
| `matching.latency.min.ns` | Gauge | Minimum command processing latency in the reporting window |
| `matching.latency.max.ns` | Gauge | Maximum command processing latency |
| `matching.latency.mean.ns` | Gauge | Mean command processing latency |
| `matching.book.depth.bids` | Gauge | Number of bid price levels (per instrument) |
| `matching.book.depth.asks` | Gauge | Number of ask price levels (per instrument) |
| `matching.book.orders.total` | Gauge | Total resting orders across all instruments on this thread |
| `matching.pool.order-state.free` | Gauge | Free OrderState pool entries |
| `matching.pool.order-entry.free` | Gauge | Free OrderEntry pool entries |
| `matching.stop.resting` | Gauge | Number of resting stop orders |
| `matching.stop.triggered` | Counter | Total stop triggers |
| `matching.stop.cascade.depth-exceeded` | Counter | Times cascade depth limit was reached |
| `matching.stop.deferred` | Gauge | Stops deferred by cascade limit, not yet re-triggered |
| `matching.stop.triggered-pending` | Gauge | Stops in TRIGGERED_PENDING state (Topology B/C) |
| `matching.smp.cancelled` | Counter | Orders cancelled by SMP |
| `matching.collar.rejected` | Counter | Market orders cancelled by collar violation |
| `queue.outbound.overflow` | Counter | Per-session outbound SPSC queue overflow (sizing bug indicator) |
| `queue.bookchanged.overflow` | Counter | BookChanged buffer pool exhaustion (slow market data consumer) |
| `matching.ha.standby.lag.sequences` | Gauge | Current standby lag (sequences behind log tail) — Feature 012 |
| `matching.ha.standby.lag.alert.total` | Counter | Cumulative lag-threshold crossings — Feature 012 |
| `matching.ha.heartbeat.miss.total` | Counter | Cumulative heartbeat miss events — Feature 012 |
| `matching.ha.replay.failure.total` | Counter | Cumulative replay failures — Feature 012 |
| `matching.ha.triggered.pending.submitted.total` | Counter | Synthetic stop commands submitted on lease acquisition — Feature 012 |
| `matching.ha.event.routing.active` | Gauge | 1 when lease held and events routing to live SPSC queues; 0 in standby — Feature 012 |
| `kill-switch.blocks.applied` | Counter | Cumulative kill-switch bulk cancellations processed — Feature 020 |

---

## 8. Module Dependencies

```
market-matching
    |
    +-- market-api (compile)
    |       Interfaces: MatchingEngine, MatchingCommand, MatchingEvent,
    |                   BookChanged, PriceReference, LeaseManager,
    |                   Transport<C,E>, SortedLongKeyMap, LongObjConsumer,
    |                   AuctionStrategy, AuctionResult, MarketStateStore
    |       Enums: Side, OrderType, ExecType, CommandType, EventType,
    |              TradingState, AuctionSubPhase, PostCloseMode,
    |              CircuitBreakerReference, AuctionStrategyType
    |       Records: AdminCommand, AdminResponse
    |
    +-- Chronicle Queue (optional, runtime)
    |       Used by: EventLogWriter, SnapshotWriter, SnapshotLoader,
    |                SequencerLogReplayer, WatermarkStore
    |       Present only in Topology B/C
    |
    +-- jetcd (optional, runtime)
    |       Used by: EtcdLeaseManager
    |       Present only in Topology B/C
    |
    +-- Agrona (transitive via Chronicle Queue / market-api)
    |       Used by: LongHashMap, IntHashMap for order state and session/firm/account-to-order indexes
    |
    +-- JUnit 5, AssertJ, Mockito (test)
    +-- JMH (test, benchmarks)
```

**Compile-time guarantees:**

- `market-matching` has NO compile-time dependency on Spring, QuickFIX/J, SBE, JCTools, or any transport/codec implementation.
- All injection points are constructor parameters (plain Java).
- `market-app` is responsible for creating `InstrumentProcessor` instances with the correct `Transport`, `Codec`, `LeaseManager`, and configuration values.

---

## 9. Design Notes

### 9.1 Allocation-Free Hot Path

Every object used on the matching thread's command-processing path is pre-allocated at startup:

| Object | Pool/Pre-allocation Strategy |
|--------|------------------------------|
| `OrderState` | `OrderStatePool` (fixed array, size = `order-state-pool-size`) |
| `OrderEntry` | `OrderEntryPool` (fixed array, same size) |
| `StopEntry` | `StopEntryPool` (fixed array, same size) |
| `ArrayDeque<OrderEntry>` | `ArrayDequePool` (pre-allocated deques for price levels) |
| `ArrayDeque<StopEntry>` | `ArrayDequePool` (pre-allocated deques for stop price levels) |
| `SortedLongKeyMap` keys/values | Pre-allocated arrays at construction |
| `MutableMatchingEvent` | One per `InstrumentProcessor`, reused |
| `MutableMatchingCommand` | One per `InstrumentProcessor`, reused for synthetic stops |
| `MutableBookChanged` | One per `InstrumentProcessor`, reused |
| `MutablePriceReference` | One per `InstrumentProcessor`, reused |
| `BookChanged` buffers | Per-instrument `BookChangedBufferPool` (SpscArrayQueue) |
| `resultList` in `ClobMatchingEngine` | Pre-allocated `ArrayList`, cleared on each `submit()` |
| `ClosingPriceStore` prices array | Pre-allocated `long[]` indexed by `instrumentId` |

**No `new` keyword appears on the hot path after startup.**

**Auction allocation note:** `AuctionResult` and `AuctionFill` instances are allocated by `AuctionStrategy.uncross()` on each auction invocation. This is acceptable because auctions are rare events and are not on the per-order hot path.

### 9.2 Single-Threaded Per Instrument

Each `InstrumentProcessor` runs on exactly one matching thread. Multiple instruments may share one thread (`instrumentId % poolSize`). Consequences:

- No locks, no CAS, no volatile on any instrument state.
- `LongHashMap`, `SortedLongKeyMap`, `ArrayDeque` are all accessed from a single thread.
- Stop trigger processing, cascade handling, and BookChanged emission all happen on the same thread -- no cross-thread coordination.
- `InstrumentStateStore`, `AuctionManager`, `CircuitBreakerMonitor`, `PostCloseManager`, and `ClosingPriceStore` are all single-threaded (matching thread only) — no locking required.
- `AdminCommandProcessor` is also called from the matching thread (thread 0 by convention) — the same single-writer constraint applies.

### 9.3 CancelAll Routing

A `CancelAll` command carries only `sessionId` (no `instrumentId`). `MdSbeInstrumentRouter` must broadcast it to ALL `InstrumentProcessor` instances because resting orders for that session may exist on any instrument. Each processor iterates its `sessionOrders` index and cancels matching orders.

`KILL_SWITCH_SESSION`, `KILL_SWITCH_FIRM`, and `KILL_SWITCH_ACCOUNT` commands also use fan-out broadcast semantics for the same reason — resting orders for the target may exist on any instrument.

For `CancelAll` (cancel-on-disconnect) and kill-switch cancellations, `BookChanged` events are coalesced: individual cancels suppress per-cancel `BookChanged` emission. A single `BookChanged` is emitted per instrument after all cancels for that instrument complete.

### 9.4 FOK Dry-Run Consistency

The `computeFillableQty()` method in `ClobMatchingEngine` mirrors the sweep traversal exactly (same price checks, same collar logic, same SMP logic) but produces no fills and no side effects. Since matching is single-threaded per instrument, the book cannot change between the dry run and the live sweep. This guarantees that if the dry run says "full fill is possible," the live sweep will achieve a full fill.

### 9.5 Stop Trigger Collar Exemption

Triggered stop-market orders are exempt from the price-protection collar. The stop price is the owner's explicit protection level; applying a collar on top would produce unexpected cancellations. Triggered stop-limit orders convert to limit orders, which are never subject to the collar.

### 9.6 Topology A vs. Topology B/C Differences

| Concern | Topology A | Topology B/C |
|---------|-----------|-------------|
| Transport | `InProcessTransport` (object references via JCTools queues) | `SequencerLogTransport` (Chronicle Queue tailer) |
| Persistence | None (in-memory only) | Chronicle Queue event log, snapshots, watermarks |
| LeaseManager | `InMemoryLeaseManager` (always held) | `EtcdLeaseManager` (TTL lease, fencing token) |
| Standby | Not applicable | Standby process tails same log, discards events until lease acquired |
| Stop trigger | Direct call to `ClobMatchingEngine.submit()` | Synthetic command submitted to sequencer; `TRIGGERED_PENDING` state |
| Crash recovery | Restart from scratch (Topology A is development/test) | Snapshot load + sequencer log replay from watermark |
| BookChanged delivery | In-memory off-path SpscArrayQueue | Chronicle Queue BookChanged log (Topology B) or Aeron (Topology C) |
| SharedMarketStateStore writes | `InstrumentProcessor` writes via VarHandle release | PhaseChange event consumer in session process updates store |

### 9.7 Startup Sequence

1. `market-app` loads configuration and creates all beans.
2. For each matching thread:
   a. Create `OrderStatePool`, `OrderEntryPool`, `StopEntryPool`, `ArrayDequePool`s.
   b. Create `OrderBook` (bids and asks), `StopList`, `ClobMatchingEngine`, `OrderManager`.
   c. Create `InstrumentStateStore`, `AuctionManager`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore` (Feature 016).
   d. Create `InstrumentProcessor` with injected transports, lease holder, and auction/phase components.
3. Create `AdminCommandProcessor` (singleton, wired by `market-app`).
4. Create `MdSbeInstrumentRouter` with `processors` array and `adminCommandProcessor`.
5. If persistence enabled (Topology B/C), `MatchingRecoveryCoordinator.recover()` (T-0210, T-0404):
   a. the newest valid venue snapshot is restored (`VenueSnapshotStore`, `VenueSnapshots`);
   b. `EventLogWriter.scanTail()` finds the last command with records in the event log and how many;
   c. `SequencerLogReplayer.replay()` applies the commands after the snapshot: silently up to that
      command, then writing the events it and every later command did not write before the stop;
   d. the RECOVERY_FENCE is written, naming the last command applied.
6. `LeaseHolder` attempts to acquire lease (blocking in Topology B/C until acquired or standby mode entered).
7. `MatchingThreadPool.start()` launches all matching threads.
8. `RecoveryHealthIndicator` reports UP; session layer gates Logon until this is true.

### 9.8 Graceful Shutdown Sequence

1. Stop accepting new commands (MPSC queue closed / sequencer log tailing stopped).
2. Drain all remaining commands to exhaustion.
3. Wait for all outbound SPSC queues to drain.
4. Market data and audit off-path queues drain.
5. If persistence enabled: `SnapshotWriter` takes a final snapshot.
6. `WatermarkStore.write()` records final position.
7. `LeaseHolder.release()` voluntarily releases lease.
8. Matching threads exit.

### 9.9 BookChangedLogWriter Chronicle Queue Dependency (CM-07)

`BookChangedLogWriter` in `market-matching` is the **write-side** Chronicle Queue appender for `BookChanged` events. It is analogous to `SequencerLogWriter` in `market-sequencer`: both classes are write-side Chronicle Queue wrappers that live in the producing module and carry a Chronicle Queue runtime dependency.

```
market-matching (this module)
    BookChangedLogWriter    -- ExcerptAppender; writes BookChanged SBE frames to CQ log
                               Chronicle Queue runtime dependency

market-transport
    BookChangedLogTransport -- ExcerptTailer; read-side only
                               Consumed by BookChangeConsumer in market-marketdata
```

`BookChangedLogTransport` in `market-transport` is the **read-side** counterpart and is never imported by `market-matching`. This mirrors the sequencer split: `market-sequencer` owns `SequencerLogWriter`, while `SequencerLogTransport` lives in `market-transport`. In both cases, the producing module holds the Chronicle Queue runtime dependency; the consuming module reads through the `Transport<C, E>` interface.

In Topology A, `BookChangedLogWriter` is replaced by an in-memory `SpscArrayQueue<BookChangedBuffer>` wired by `market-app`. The class is a no-op wrapper when persistence is disabled.

### 9.10 Snapshot Trigger Delivery from SnapshotScheduler to Matching Thread (AL-04)

`SnapshotScheduler` in `market-app` fires on a Spring `@Scheduled` background thread. The matching thread is single-threaded per instrument and must not be interrupted or blocked by the scheduler thread. The chosen mechanism is:

**Mechanism (c): `volatile boolean snapshotRequested` flag polled by the matching thread.**

Each `InstrumentProcessor` exposes:

```java
// Written by SnapshotScheduler (Spring @Scheduled thread)
volatile boolean snapshotRequested;

// Called by InstrumentProcessor event loop at the end of each processCommand() call
void pollSnapshotRequest() {
    if (snapshotRequested) {
        snapshotRequested = false;
        snapshotWriter.write(instrumentId, lastAppliedSeqNo, bids, asks, stopList);
        watermarkStore.write(lastAppliedSeqNo);
    }
}
```

`SnapshotScheduler` sets `processor.snapshotRequested = true` for each `InstrumentProcessor` and returns immediately. The matching thread reads and clears the flag at the end of its next `processCommand()` call (not on the hot path of a command — only after the command loop iteration completes). This approach:

- Requires no queue, no sentinel command, and no cross-thread synchronization beyond the `volatile` write/read.
- Does not interrupt the matching thread between commands.
- Tolerates a late snapshot (up to one command-loop iteration delay) without any correctness concern.
- Is safe because `snapshotWriter.write()` is called from the matching thread (the sole owner of `OrderBook` and `StopList` state), not from the scheduler thread.

**Rationale for choosing (c) over alternatives:**

| Option | Mechanism | Rejected reason |
|--------|-----------|-----------------|
| (a) `SNAPSHOT_TRIGGER` sentinel in `MpscArrayQueue` | Special command value routed via normal command path | Mixes control-plane signals with order-entry commands; complicates `MdSbeInstrumentRouter` dispatch |
| (b) Separate `SpscArrayQueue<SnapshotTrigger>` | A dedicated trigger queue per matching thread | Adds a queue poll on every event loop iteration; more infrastructure for a rare event |
| (c) `volatile boolean` flag | Scheduler sets flag; matching thread polls | Simplest; no allocation; no queue overhead; one `volatile` read per command iteration |

### 9.11 AdminCommandProcessor Thread Routing (CM-21)

`AdminCommandProcessor` is a singleton owned by `MdSbeInstrumentRouter`. It must be called from a single designated thread to satisfy the single-writer constraint on `InstrumentStateStore`. By convention, `MdSbeInstrumentRouter` always calls `adminCommandProcessor.process()` on thread 0 (the matching thread assigned to shard 0).

In a single-shard deployment, thread 0 is the only matching thread — no special routing is needed. In a multi-shard deployment, `MdSbeInstrumentRouter` for shard 0 handles all admin commands; shards 1..N never call `adminCommandProcessor`. This is enforced by the fact that the sequencer routes all admin command frames through a single log entry, and all processes reading that log route admin frames identically to thread 0's `MdSbeInstrumentRouter`.

This design ensures `InstrumentStateStore` mutations are always single-threaded with zero locking overhead, consistent with the overall single-threaded-per-instrument constraint.

### 9.12 MarketDataStandbyLagMonitor Placement

`MarketDataStandbyLagMonitor` (Feature 013) monitors lag of the `BookChanged` event stream in the market data layer. It belongs in `market-marketdata`, not in `market-matching`. This module contains `StandbyLagMonitor`, which monitors the sequencer command log lag — a distinct concern.

---

## Change Log

| Version | Date | Change | Reason |
|---------|------|--------|--------|
| 1.1 | 2026-03-18 | Added `InstrumentStateStore.java` and `TradingState.java` to §2 Package Structure and §3 Class Inventory with "activated by Feature 016" notes | CM-09: these classes were absent from the module design despite being required by Feature 016 (Market Phases and Auctions) and referenced in the domain model |
| 1.1 | 2026-03-18 | Added §5.14 `BookChangedBuffer` and `BookChangedBufferPool` class detail; clarified that `BookChangedBuffer` is a standalone class (not a subclass of `UnsafeBuffer`) that wraps an Agrona `UnsafeBuffer` field and implements the `BookChanged` interface | CM-13: the original class inventory listed `BookChangedBuffer` without explaining its structure or relationship to Agrona `DirectBuffer` |
| 1.1 | 2026-03-18 | Added §9.9 Design Note clarifying that `BookChangedLogWriter` in `market-matching` is the write-side Chronicle Queue appender, carries a Chronicle Queue runtime dependency, and that `BookChangedLogTransport` in `market-transport` is the read-side only | CM-07: the write/read split between the two classes was undocumented, risking confusion about which module owns the Chronicle dependency |
| 1.1 | 2026-03-18 | Added §9.10 Design Note defining the snapshot trigger delivery mechanism: a `volatile boolean snapshotRequested` flag on each `InstrumentProcessor`, set by `SnapshotScheduler` and polled by the matching thread at the end of each command iteration; included rationale for choosing this over sentinel-command and dedicated-queue alternatives | AL-04: the mechanism by which `SnapshotScheduler` (Spring `@Scheduled` thread) delivers a trigger to the single-threaded matching thread was unspecified |
| 1.1 | 2026-03-18 | Renumbered old §5.14 "Persistence Classes" to §5.15 and old §5.15 "LeaseManager Implementations" to §5.16 to accommodate the new §5.14 `BookChangedBuffer` section | Housekeeping following CM-13 insertion |
| 1.2 | 2026-03-18 | Added all Feature 016 (Market Phases/Auctions) classes to §2 Package Structure, §3 Class Inventory, and new §5.15 Auction Classes: `AuctionManager`, `MaxVolumeAuctionStrategy`, `MaxVolumeMidpointAuctionStrategy`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore`; expanded `InstrumentStateStore` detail including public `transition(instrumentId, targetState)` method | AL-12: these classes were missing from the module design despite being fully specified in the Feature 016 tech design document |
| 1.2 | 2026-03-18 | Added `AdminCommandProcessor` to §2 Package Structure, §3 Class Inventory, and new §5.16 with full constructor dependencies and thread-safety notes | CM-21: `AdminCommandProcessor` (Feature 021) was not documented in the module design |
| 1.2 | 2026-03-18 | Expanded §5.6 `MdSbeInstrumentRouter` with the full dispatch table covering `AdminCommand` (templateId=7), `StateTransition` (commandType=5), `CANCEL_ALL` (commandType=4), and `KILL_SWITCH_*` (commandTypes 6/7/8) routing; established canonical commandType allocation (5=StateTransition, 6=KillSwitchSession, 7=KillSwitchFirm, 8=KillSwitchAccount) | CM-20: the MdSbeInstrumentRouter dispatch table was incomplete and did not document the AdminCommand routing path or the StateTransition/kill-switch fan-out rules |
| 1.2 | 2026-03-18 | Added `StandbyLagMonitor` and `MatchingHaMetrics` to §2 Package Structure, §3 Class Inventory, and new §5.19 with key fields and `checkLag()` method; added HA counter slots to §7 Metrics; added §9.12 note clarifying that `MarketDataStandbyLagMonitor` belongs in `market-marketdata` | AL-15: resolved `MarketDataStandbyLagMonitor` placement question — it belongs in `market-marketdata`; `StandbyLagMonitor` for the command log belongs here |
| 1.2 | 2026-03-18 | Extended `OrderState` with `firmId` and `accountId` fields; updated `OrderManager` to include `firmOrders` and `accountOrders` indexes and `cancelAllForFirm/Account` methods; updated byte footprint estimate to ~128–136 bytes | Feature 020: kill-switch requires firm and account secondary indexes for bulk cancellation |
| 1.2 | 2026-03-18 | Renumbered §5.15 Auction Classes, §5.16 AdminCommandProcessor, §5.17 Persistence Classes, §5.18 LeaseManager Implementations, §5.19 StandbyLagMonitor to accommodate new sections | Housekeeping |
| 1.2 | 2026-03-18 | Updated `InstrumentProcessor` class detail with Feature 016 fields (`stateStore`, `auctionManager`, `cbMonitor`, `postCloseManager`, `closingPriceStore`, `circuitBreakerPendingTransition`, `collectionTimerDeadlineNanos`, `pendingStateTransition`) and extended `processCommand()` flow | AL-12/Feature 016 integration |
| 1.2 | 2026-03-18 | Added §9.11 Design Note on `AdminCommandProcessor` thread routing (CM-21 admin thread 0 convention) | CM-21: thread-safety guarantee for `AdminCommandProcessor` was not documented |
| 1.2 | 2026-03-18 | Added Feature 016 configuration properties to §6 Configuration table | Feature 016 properties were absent from the module design's config section |
| 1.3 | 2026-03-19 | Added `IcebergPriorityMode.java`, `IcebergDisplayChangePriority.java`, `IcebergHiddenChangePriority.java` to §2 Package Structure with file-level comments | CM-23: three Feature 023 enums were missing from the module design's package structure |
| 1.3 | 2026-03-19 | Added `IcebergPriorityMode`, `IcebergDisplayChangePriority`, `IcebergHiddenChangePriority` to §3 Class Inventory with responsibility descriptions | CM-23: class inventory did not list the Feature 023 iceberg configuration enums |
| 1.3 | 2026-03-19 | Extended §5.1 `ClobMatchingEngine` constructor with three new parameters: `IcebergPriorityMode`, `IcebergDisplayChangePriority`, `IcebergHiddenChangePriority` | CM-23: Feature 023 requires these enums to be injected at construction so the engine can apply the configured refill priority policy |
| 1.3 | 2026-03-19 | Extended §5.8 `OrderState` with five iceberg fields: `displayQty`, `hiddenQty`, `isIceberg`, `pendingRefill`, `pendingRefillEntry`; updated `reset()` contract; updated byte footprint estimate to ~152–160 bytes | CM-23 / Feature 023: `OrderState` must carry iceberg clip and reserve state for the matching thread's refill logic |
| 1.3 | 2026-03-19 | Extended §5.10 `StopEntry` with `displayQty` field; added iceberg note explaining how the field propagates to the synthetic `MatchingCommand` on stop trigger | CM-23 / Feature 023: iceberg stop-limit orders must carry the display clip through the stop list until they trigger |
| 1.3 | 2026-03-19 | Updated `MutableMatchingCommand.fromStopEntry()` to set `displayQuantity = entry.displayQty()` (and force it to zero for STOP → MARKET conversions per ICE-03) | CM-23 / Feature 023: triggered stop-limit iceberg orders must propagate the display clip into the synthetic command |
| 1.3 | 2026-03-19 | Updated §5.17 `SnapshotWriter` file format to include iceberg fields (`displayQty`, `hiddenQty`) in both the order-book and stop-list sections; added snapshot version field to header; documented backward-compatibility contract | CM-23 / Feature 023: `SnapshotWriter`/`SnapshotLoader` must persist iceberg state so iceberg orders recover correctly after a crash |
| 1.3 | 2026-03-19 | Updated §5.17 `SnapshotLoader` Javadoc to document iceberg `OrderState` field re-population on load and version-based backward compatibility | CM-23 / Feature 023: recovery path must restore `isIceberg`, `displayQty`, `hiddenQty` so refill resumes correctly |
| 1.3 | 2026-03-19 | Added five iceberg config properties to §6 Configuration table: `iceberg-priority`, `iceberg-display-change-priority`, `iceberg-hidden-change-priority`, `min-display-qty` (global and per-instrument) | CM-23 / Feature 023: these properties configure the three new enums and the global/per-instrument minimum display quantity |
| 1.3 | 2026-03-19 | Added full enum definitions with Javadoc for `IcebergPriorityMode`, `IcebergDisplayChangePriority`, `IcebergHiddenChangePriority` to §6 Configuration enums block | CM-23: enum values and their semantics were not documented in the module design |
