# Feature Implementation Design: 001 — CLOB Matching Engine

> Source: docs/system-design/features/001-clob-matching-engine/
> Status: Design complete (requirements and design.md finalised; implementation pending)

---

## Summary

The CLOB matching engine is the first `MatchingEngine` implementation. It enforces strict price-time priority via two `SortedLongKeyMap`-backed `OrderBook` sides (bids/asks), matches incoming orders against all available opposite-side price levels in a single `submit()` call, and supports configurable self-match prevention, cancel/replace time-priority modes, market-order no-liquidity behaviour, and a market-order price-protection collar. The key implementation challenge is satisfying the allocation-free hot-path constraint (NFR N-03) while managing resting-order records, per-level `ArrayDeque` instances, and the `resultList` of fill events — all of which must come from pre-allocated pools rather than per-order heap allocation.

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-api` | New classes | `SortedLongKeyMap<V>`, `MatchingEngine` interface, `MatchingCommand` accessor interface, `MatchingEvent` accessor interface, `Side`, `OrderType`, `ExecType`, `CancelReplacePriority`, `SelfMatchPrevention`, `SelfMatchPreventionKey`, `MarketOrderNoLiquidity`, `MarketOrderPriceProtection`, `CollarReference` enums |
| `market-matching` | New classes | `ClobMatchingEngine`, `OrderBook`, `OrderEntry`, `OrderEntryPool`, `ArrayDequePool`, `OrderState`, `OrderStatePool`, `OrderManager`, `StopList`, `StopEntry`, `StopEntryPool`, `InstrumentProcessor`, `MdSbeInstrumentRouter`, `MatchingThreadPool`, `MutableMatchingCommand`, `MutableMatchingEvent`, `MutableBookChanged`, `MutablePriceReference`, `BookChangedBufferPool`, `PoolExhaustedException` |
| `market-app` | Modified | `MarketConfigValidator` — adds collar width-bps, pool-size, and price-level-cap validation rules; `TopologyAConfiguration` constructs and wires all matching classes |

---

## SBE Wire Format Changes

No new SBE templates are required for this feature. The existing `MatchingCommand` (templateId=1, 72 bytes) and `MatchingEvent` (templateId=2, 52 bytes) schemas defined in `docs/tech-design/serialization.md` cover all fields needed by the CLOB engine. No field additions are needed.

**Relevant existing fields used by this feature:**

| Message | Field | Wire code | Significance |
|---------|-------|-----------|--------------|
| `MatchingCommand` | `commandType` | 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll | Dispatch in `InstrumentProcessor` |
| `MatchingCommand` | `orderType` | 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit | Routing in `OrderManager` |
| `MatchingCommand` | `side` | 0=Buy, 1=Sell | Which book side to match |
| `MatchingCommand` | `accountId` | int32 | SMP detection key (ACCOUNT mode) |
| `MatchingCommand` | `firmId` | int32 | SMP detection key (FIRM mode) |
| `MatchingCommand` | `price` | int64 fixed-point × 10,000 | Limit price; 0 for market orders |
| `MatchingCommand` | `stopPrice` | int64 fixed-point × 10,000 | Stop trigger; 0 if not applicable |
| `MatchingEvent` | `execType` | 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired | Fill/status discrimination |
| `MatchingEvent` | `fillPrice` | int64 fixed-point × 10,000 | Resting order's price (Rule 3) |

---

## New Classes

### `SortedLongKeyMap<V>` (`com.soliscode.market.api`)

**Purpose:** Allocation-free sorted map from `long` keys to values, backed by pre-allocated parallel arrays; replaces `TreeMap` to eliminate hot-path allocation.
**Module:** `market-api`
**Thread safety:** Single-threaded (callers must not share a cursor or concurrent-modify)
**Dependencies:** None (pure JDK; no domain imports)

#### Key Methods

```java
// Construct with fixed capacity — no growth after construction
SortedLongKeyMap(int capacity)

// Insert key-value pair; binary-search insert + System.arraycopy shift; O(log N) + O(N)
void put(long key, V value)

// Remove by key; System.arraycopy shift; O(log N) + O(N)
V remove(long key)

// O(log N) lookup
V get(long key)

// O(1) best (lowest) key access
long firstKey()
long lastKey()

// Returns current entry count
int size()
boolean isEmpty()
boolean isFull()  // size() == capacity

// Primitive index-based iteration (no Iterator object allocated)
// Caller advances a local int index variable from 0 to size()-1
long keyAt(int index)
V    valueAt(int index)
```

#### State

```java
private final long[] keys;    // parallel key array, pre-allocated to capacity
private final V[]    values;  // parallel value array, pre-allocated to capacity
private int          size;    // current entry count
```

---

### `MatchingEngine` (`com.soliscode.market.api`)

**Purpose:** Pluggable interface that all matching-engine implementations satisfy.
**Module:** `market-api`
**Thread safety:** Single-threaded per instrument (owned by one `InstrumentProcessor`)
**Dependencies:** `MatchingCommand`, `MatchingEvent`

#### Key Methods

```java
// Submit a command; returns pre-allocated list of resulting events
// The returned list is owned by the engine; callers must consume before the next submit() call
List<MatchingEvent> submit(MatchingCommand command)

// FOK dry-run: compute fillable quantity without modifying book state
// Used by OrderManager to pre-check FOK before live submit
long computeFillableQty(MatchingCommand command)

// Sweep price accessors — read by InstrumentProcessor after submit()
// Both return Long.MIN_VALUE if no fills occurred (sentinel: skip stop trigger check)
long sweepHighPx()
long sweepLowPx()

// Last trade price — maintained by engine; accessible for collar reference
long lastTradePx()
void setLastTradePx(long px)
```

---

### `ClobMatchingEngine` (`com.soliscode.market.matching`)

**Purpose:** First `MatchingEngine` implementation; strict price-time priority CLOB with configurable SMP, cancel/replace priority, no-liquidity behaviour, and price-protection collar.
**Module:** `market-matching`
**Thread safety:** Single-threaded (owned by one `InstrumentProcessor`)
**Dependencies:** `OrderBook` (×2: bids, asks), `OrderEntryPool`, `ArrayDequePool<OrderEntry>`, all config enums

#### Key Methods

```java
ClobMatchingEngine(
    int maxPriceLevels,              // = market.matching.max-price-levels-per-instrument
    CancelReplacePriority cancelReplacePriority,
    SelfMatchPrevention smpMode,
    SelfMatchPreventionKey smpKey,
    MarketOrderNoLiquidity noLiquidityMode,
    MarketOrderPriceProtection priceProtection,
    int collarWidthBps,
    CollarReference collarReference,
    OrderEntryPool orderEntryPool,
    ArrayDequePool<OrderEntry> dequePool
)

@Override
List<MatchingEvent> submit(MatchingCommand command)
// Dispatches by commandType:
//   NEW_ORDER  → sweep + rest / reject / hold depending on order type and no-liquidity mode
//   CANCEL     → remove from bids/asks; emit ExecType=Cancelled
//   CANCEL_REPLACE → remove old, re-insert with new params; sweep if immediately marketable
//   CANCEL_ALL → iterate session-to-order index; cancel each; coalesced BookChanged after

@Override
long computeFillableQty(MatchingCommand command)
// Read-only traversal of opposite side; same collar and SMP filters as live sweep

long sweepHighPx()   // highest fill price produced in the most recent submit()
long sweepLowPx()    // lowest fill price produced in the most recent submit()
long lastTradePx()   // most recent fill price; used as LAST_TRADE collar reference
void setLastTradePx(long px)
```

#### State

```java
// Configuration (immutable after construction)
private final CancelReplacePriority cancelReplacePriority;
private final SelfMatchPrevention   smpMode;
private final SelfMatchPreventionKey smpKey;
private final MarketOrderNoLiquidity noLiquidityMode;
private final MarketOrderPriceProtection priceProtection;
private final int collarWidthBps;
private final CollarReference collarReference;

// Book sides
private final OrderBook bids;      // key = Long.MAX_VALUE - price (descending price order)
private final OrderBook asks;      // key = price (ascending price order)

// Held market orders (HOLD mode only)
private final long[] heldBuyMarketOrders;    // ring buffer of orderIds, size = pool capacity
private final long[] heldSellMarketOrders;
private int heldBuyHead, heldBuyTail;
private int heldSellHead, heldSellTail;

// Per-call sweep state (reset at start of each submit())
private final List<MatchingEvent> resultList;  // pre-allocated ArrayList; cleared on entry
private long sweepHighPx;   // sentinel Long.MIN_VALUE when no fills
private long sweepLowPx;

// Last trade price (updated after each fill; used for LAST_TRADE collar reference)
private long lastTradePx;
```

---

### `OrderBook` (`com.soliscode.market.matching`)

**Purpose:** Manages one side of the CLOB (bids or asks) via a `SortedLongKeyMap<ArrayDeque<OrderEntry>>`.
**Module:** `market-matching`
**Thread safety:** Single-threaded
**Dependencies:** `SortedLongKeyMap`, `ArrayDequePool<OrderEntry>`, `OrderEntry`

#### Key Methods

```java
OrderBook(int maxLevels, ArrayDequePool<OrderEntry> dequePool, boolean invertedKeys)
// invertedKeys=true for bids: stored at key = Long.MAX_VALUE - price

// Insert order at tail of its price level; claims deque from pool if new level
void insert(OrderEntry entry)

// Remove order by orderId and price; returns deque to pool if level empties
OrderEntry remove(long orderId, long price)

// Remove from the head of the first (best) level — used during sweep
OrderEntry pollBest()

// Returns best price (highest bid or lowest ask), Long.MIN_VALUE if empty
long bestPrice()

boolean isEmpty()
int levelCount()

// Index-based sweep iteration (no Iterator allocation)
// Returns key at position 0 (best level)
long bestLevelKey()
// Deque at position i (for iteration from best to worst)
ArrayDeque<OrderEntry> levelAt(int i)

// O(depth) depth snapshot for BookChanged; writes into caller-supplied parallel arrays
void depthSnapshot(int depth, long[] outPrices, long[] outQuantities, int[] outCounts)
```

#### State

```java
private final SortedLongKeyMap<ArrayDeque<OrderEntry>> levels;
private final ArrayDequePool<OrderEntry> dequePool;
private final boolean invertedKeys;
```

---

### `OrderEntry` (`com.soliscode.market.matching`)

**Purpose:** Value object representing one resting order in the `OrderBook`; pooled by `OrderEntryPool`.
**Module:** `market-matching`
**Thread safety:** Single-threaded (owned by matching thread)
**Dependencies:** None

#### Key Methods

```java
void init(long orderId, long price, long quantity, long entryNanos, int accountId, int firmId,
          long displayQty, long minQty)
void reset()
// All fields accessible via getters; mutable via setters (quantity updated on partial fill)
```

#### State

```java
private long orderId;
private long price;        // fixed-point x 10,000; determined at book insert time
private long quantity;     // current resting quantity (decremented on partial fill)
private long entryNanos;   // monotonic nanoseconds; FIFO tiebreaker within price level
private int  accountId;    // SMP detection (ACCOUNT mode)
private int  firmId;       // SMP detection (FIRM mode)
private long displayQty;   // iceberg display clip; 0 = non-iceberg
private long minQty;       // minimum fill quantity; 0 = not specified
```

---

### `OrderEntryPool` (`com.soliscode.market.matching`)

**Purpose:** Fixed-size pool of pre-allocated `OrderEntry` instances; eliminates per-resting-order allocation.
**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread only)
**Dependencies:** `OrderEntry`

#### Key Methods

```java
OrderEntryPool(int capacity)            // pre-allocates capacity OrderEntry objects
OrderEntry claim()                      // returns null if exhausted
void release(OrderEntry entry)
int available()
```

---

### `ArrayDequePool<T>` (`com.soliscode.market.matching`)

**Purpose:** Fixed-size pool of pre-allocated `ArrayDeque<T>` instances; eliminates per-price-level allocation.
**Module:** `market-matching`
**Thread safety:** Single-threaded
**Dependencies:** None

#### Key Methods

```java
ArrayDequePool(int capacity, int dequeInitialCapacity)
ArrayDeque<T> claim()       // returns null if exhausted
void release(ArrayDeque<T> deque)  // calls deque.clear() before returning to pool
```

---

### `OrderState` (`com.soliscode.market.matching`)

**Purpose:** Minimal per-order lifecycle record maintained by the matching layer; pooled by `OrderStatePool`.
**Module:** `market-matching`
**Thread safety:** Single-threaded
**Dependencies:** None

#### Key Methods

```java
void reset()
// Accessors and mutators for all fields below
```

#### State

```java
private long orderId;
private int  sessionId;      // derived from upper 16 bits of orderId
private int  side;           // Side.wireValue()
private int  orderType;      // OrderType.wireValue()
private long leavesQty;
private long cumQty;
private int  status;         // 0=WORKING, 1=FILLED, 2=CANCELLED

public static final int WORKING   = 0;
public static final int FILLED    = 1;
public static final int CANCELLED = 2;
```

---

### `OrderStatePool` (`com.soliscode.market.matching`)

**Purpose:** Fixed-size array-backed pool of `OrderState` instances sized by `market.matching.order-state-pool-size`.
**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread only)
**Dependencies:** `OrderState`

#### Key Methods

```java
OrderStatePool(int capacity)       // pre-allocates capacity OrderState objects
OrderState claim()                 // returns null if exhausted
void release(OrderState state)     // calls state.reset(); O(1) stack-style reclaim
int available()
```

#### State

```java
private final OrderState[] pool;
private int freeHead;    // stack pointer; claim increments, release decrements
```

---

### `OrderManager` (`com.soliscode.market.matching`)

**Purpose:** Maintains order lifecycle state, orchestrates matching dispatch, owns the session→orders index for `CancelAll`.
**Module:** `market-matching`
**Thread safety:** Single-threaded
**Dependencies:** `OrderStatePool`, `ClobMatchingEngine`, `StopList`, `LongHashMap` (Agrona), `IntHashMap` (Agrona), `LongArrayList` (Agrona)

#### Key Methods

```java
OrderManager(OrderStatePool statePool, PoolExhaustionPolicy exhaustionPolicy)

// Processes a single MatchingCommand through the order lifecycle.
// Returns pre-allocated list of MatchingEvents (owned by the engine; cleared on entry).
// For IOC/FOK: includes residual cancellation events in the returned list.
// For Stop/StopLimit: adds to StopList instead of submitting to engine.
List<MatchingEvent> process(MatchingCommand command, ClobMatchingEngine engine, StopList stopList)

// Cancels all resting orders for a session; used by CancelAll and cancel-on-disconnect
void cancelAll(int sessionId, ClobMatchingEngine engine, StopList stopList, List<MatchingEvent> out)
```

#### State

```java
private final LongHashMap<OrderState>      orderStates;    // orderId -> OrderState
private final IntHashMap<LongArrayList>    sessionOrders;  // sessionId -> [orderId]
private final OrderStatePool               statePool;
private final PoolExhaustionPolicy         poolExhaustionPolicy;
```

---

### `StopList` (`com.soliscode.market.matching`)

**Purpose:** Resting stop and stop-limit orders indexed by trigger price; checked after every fill via `checkTriggers(highPx, lowPx)`.
**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread)
**Dependencies:** `SortedLongKeyMap`, `ArrayDequePool<StopEntry>`, `StopEntryPool`, `LongHashMap`

#### Key Methods

```java
StopList(int maxLevels, StopEntryPool entryPool, ArrayDequePool<StopEntry> dequePool,
         int cascadeDepthLimit)

void add(StopEntry entry)
StopEntry remove(long orderId)

// Called after each fill sweep; returns triggered stops in price-then-time order.
// Buy stops: stopPrice <= highPx. Sell stops: stopPrice >= lowPx.
// Cascade depth limited by cascadeDepthLimit (config: market.matching.stop-cascade-depth-limit).
List<StopEntry> checkTriggers(long highPx, long lowPx)

boolean isEmpty()
int size()
```

#### State

```java
// buy stops: key = stopPrice ascending; lowest trigger checked first (Rule: triggered when highPx >= stopPrice)
private final SortedLongKeyMap<ArrayDeque<StopEntry>> buyStopsByPrice;
// sell stops: key = Long.MAX_VALUE - stopPrice; highest trigger checked first (triggered when lowPx <= stopPrice)
private final SortedLongKeyMap<ArrayDeque<StopEntry>> sellStopsByPrice;
// O(1) cancel lookup by orderId
private final LongHashMap<StopEntry> stopIndex;
private final StopEntryPool         entryPool;
private final ArrayDequePool<StopEntry> dequePool;
private final int cascadeDepthLimit;
```

---

### `StopEntry` (`com.soliscode.market.matching`)

**Purpose:** Value object representing a resting stop or stop-limit order in the `StopList`; pooled.
**Module:** `market-matching`
**Thread safety:** Single-threaded

#### State

```java
private long orderId;
private long stopPrice;      // trigger price (fixed-point x 10,000)
private int  orderType;      // STOP (4) or STOP_LIMIT (5)
private long limitPrice;     // for StopLimit: limit price after trigger conversion
private int  side;           // 0=Buy, 1=Sell
private long quantity;
private int  accountId;      // carried into synthetic command for SMP
private int  firmId;
private int  sessionId;      // for routing synthetic events
private int  state;          // 0=RESTING, 1=TRIGGERED_PENDING, 2=REMOVED
private long entryNanos;     // FIFO tiebreaker within a trigger-price level

public static final int RESTING           = 0;
public static final int TRIGGERED_PENDING = 1;
public static final int REMOVED           = 2;
```

---

### `InstrumentProcessor` (`com.soliscode.market.matching`)

**Purpose:** Single-threaded owner of all mutable matching state for one or more instruments; central dispatch point on the matching thread.
**Module:** `market-matching`
**Thread safety:** Single-threaded (runs on one `matching-{N}` thread)
**Dependencies:** `OrderManager`, `ClobMatchingEngine`, `StopList`, `BookChangedBufferPool`, `LeaseHolder`, pre-allocated event templates

#### Key Methods

```java
InstrumentProcessor(
    OrderManager orderManager,
    ClobMatchingEngine matchingEngine,
    StopList stopList,
    BookChangedBufferPool bookChangedPool,
    Transport<?, MatchingEvent> sessionTransport,
    Transport<?, ?> marketDataTransport,
    Transport<?, ?> auditTransport,
    LeaseHolder leaseHolder   // null in Topology A (InMemoryLeaseManager always held)
)

// Primary entry point: called by MdSbeInstrumentRouter per sequenced command.
// Steps: idempotency guard -> OrderManager.process() -> routeEvent() for each event
//        -> if fills: StopList.checkTriggers() -> process triggered stops (cascade loop)
//        -> emitBookChangedIfNeeded() -> update lastAppliedSeqNo
void processCommand(long seqNo, MatchingCommand command)
```

#### State

```java
private final OrderManager          orderManager;
private final ClobMatchingEngine    matchingEngine;
private final StopList              stopList;
private final BookChangedBufferPool bookChangedPool;

// Outbound transports (injected by market-app)
private final Transport<?, MatchingEvent> sessionTransport;
private final Transport<?, ?>            marketDataTransport;
private final Transport<?, ?>            auditTransport;

private final LeaseHolder leaseHolder;

// Pre-allocated reusable event instances (reset and populated per command)
private final MutableMatchingEvent   eventTemplate;
private final MutableBookChanged     bookChangedTemplate;
private final MutablePriceReference  priceRefTemplate;
private final MutableMatchingCommand syntheticCommand;   // for triggered stop re-submission

// Sequence and best-price tracking
private long lastAppliedSeqNo;
private long previousBestBid;    // Long.MIN_VALUE = no prior bid
private long previousBestAsk;    // Long.MIN_VALUE = no prior ask
```

---

### `MdSbeInstrumentRouter` (`com.soliscode.market.matching`)

**Purpose:** Strips the 8-byte sequence header from `SequencedCommand` frames and routes command payloads to the owning `InstrumentProcessor` by `instrumentId % poolSize`.
**Module:** `market-matching`
**Thread safety:** Single-threaded (called from the single matching thread that owns the tailer)
**Dependencies:** `InstrumentProcessor[]`

#### Key Methods

```java
MdSbeInstrumentRouter(InstrumentProcessor[] processors)

// Routes a command to the correct InstrumentProcessor.
// CancelAll (no instrumentId): routed to ALL processors.
void route(long seqNo, MatchingCommand command)
```

---

### `MatchingThreadPool` (`com.soliscode.market.matching`)

**Purpose:** Creates and manages the fixed pool of matching threads; assigns instruments by `instrumentId % poolSize`.
**Module:** `market-matching`
**Thread safety:** Setup/teardown only; not called on hot path
**Dependencies:** `InstrumentProcessor[]`, `MdSbeInstrumentRouter`

#### Key Methods

```java
MatchingThreadPool(int poolSize, InstrumentProcessor[] processors)
void start()
void shutdown()
```

---

### `MutableMatchingCommand` (`com.soliscode.market.matching`)

**Purpose:** Mutable POJO implementing the `MatchingCommand` accessor interface; used for in-process synthetic stop-trigger commands.
**Module:** `market-matching`
**Thread safety:** Single-threaded (pre-allocated per `InstrumentProcessor`, reset per use)
**Dependencies:** `MatchingCommand` (market-api interface)

---

### `MutableMatchingEvent` (`com.soliscode.market.matching`)

**Purpose:** Mutable POJO implementing the `MatchingEvent` accessor interface; pre-allocated per `InstrumentProcessor` for in-process event production.
**Module:** `market-matching`
**Thread safety:** Single-threaded

---

### `PoolExhaustedException` (`com.soliscode.market.matching`)

**Purpose:** Thrown by `OrderStatePool.claim()` when `pool-exhaustion-policy=THROW`; signals that `InstrumentProcessor` should log FATAL and halt the instrument.
**Module:** `market-matching`
**Thread safety:** N/A

---

## Modified Classes

### `MarketConfigValidator` (`com.soliscode.market.app`)

**Changes:**
- Add validation: `COLLAR` mode active and `market.matching.market-order-collar.width-bps < 1` → fail startup with `"Collar width-bps must be ≥ 1"`.
- Add validation: `order-state-pool-size < max-resting-orders` → fail startup with descriptive message.
- Add WARN (not fail): `order-state-pool-size < N × max-resting-orders` where N = number of configured sessions → emit pool-sizing warning per Rule 11.
- Add validation: `market.matching.max-price-levels-per-instrument < 1` → fail startup.

### `MarketProperties` (`com.soliscode.market.app`)

**Changes:**
- Add nested `Matching` record fields: `cancelReplacePriority`, `selfMatchPrevention`, `selfMatchPreventionKey`, `marketOrderNoLiquidity`, `marketOrderPriceProtection`, `collarReference`, `collarWidthBps`, `orderStatePoolSize`, `poolExhaustionPolicy`, `maxPriceLevelsPerInstrument`, `stopCascadeDepthLimit`.
- `market.matching.order-pool-size` accepted as deprecated alias for `order-state-pool-size` (backward compatibility).

### `TopologyAConfiguration` (`com.soliscode.market.app`)

**Changes:**
- Constructs and wires: `OrderStatePool`, `OrderEntryPool`, `ArrayDequePool<OrderEntry>`, `ArrayDequePool<StopEntry>`, `StopEntryPool`, `OrderBook` (×2 per instrument), `StopList`, `ClobMatchingEngine`, `OrderManager`, `InstrumentProcessor` (one per instrument partition), `MdSbeInstrumentRouter`, `MatchingThreadPool`.
- Passes all config enums from `MarketProperties.Matching` into `ClobMatchingEngine` constructor.

---

## Data Flow

### Scenario: New Limit Order — No Match (order rests in book)

1. `MdSbeInstrumentRouter.route(seqNo, command)` receives a `MatchingCommand` with `commandType=NEW_ORDER`, `orderType=LIMIT`.
2. `InstrumentProcessor.processCommand(seqNo, command)` is called on the matching thread. Idempotency guard passes (`seqNo > lastAppliedSeqNo`).
3. `OrderManager.process(command, engine, stopList)`:
   a. Claims `OrderState` from `OrderStatePool`; initialises `WORKING`, `leavesQty=quantity`, `cumQty=0`.
   b. Adds `orderId` to `sessionOrders[sessionId]`.
   c. Emits `ExecType=New` event (using pre-allocated `MutableMatchingEvent`).
   d. Calls `ClobMatchingEngine.submit(command)`.
4. `ClobMatchingEngine.submit(command)`:
   a. Clears `resultList`; sets `sweepHighPx = sweepLowPx = Long.MIN_VALUE`.
   b. Checks opposite book (asks): `asks.bestPrice() > command.price()` → no match.
   c. Checks price-level cap on bids side: `bids.levelCount() < maxPriceLevels` or level already exists → ok.
   d. Claims `OrderEntry` from `OrderEntryPool`; initialises with `orderId`, `price`, `quantity`, `entryNanos=nanoTime()`, `accountId`, `firmId`.
   e. Calls `bids.insert(entry)` — binary-search insert into `SortedLongKeyMap`, claim `ArrayDeque` from pool if new level.
   f. Crossed-book guard: `bids.bestPrice() < asks.bestPrice()` (or either empty) → ok.
   g. Returns empty `resultList`.
5. No fill events produced; `StopList.checkTriggers()` not called (both sweep sentinels are `Long.MIN_VALUE`).
6. `InstrumentProcessor.emitBookChangedIfNeeded()`: best bid changed (new level or improved price) → populates `MutableBookChanged` from `bids.depthSnapshot()` and `asks.depthSnapshot()`, writes to `marketDataTransport`; populates `MutablePriceReference`, writes to `sessionTransport` SPSC.
7. `lastAppliedSeqNo` updated.

### Scenario: New Limit Order — Full Multi-Level Sweep (3 levels consumed)

1. `MdSbeInstrumentRouter.route(seqNo, command)` delivers an aggressive buy limit order with `price` crossing 3 ask price levels.
2. `InstrumentProcessor.processCommand(seqNo, command)` runs.
3. `OrderManager.process()`: claims `OrderState`, emits `ExecType=New`, calls `engine.submit(command)`.
4. `ClobMatchingEngine.submit(command)`:
   a. Clears state; captures collar reference price (once at start of `submit()`).
   b. Main sweep loop: while `leavesQty > 0` and `asks.bestPrice() <= command.price()`:
      - Level 1 (ask price 100.00): dequeues first `OrderEntry` (oldest); SMP check passes; fills `min(resting.qty, leavesQty)`. Produces two fill events (resting and aggressive). Updates `sweepHighPx`, `sweepLowPx`, `lastTradePx`. If resting fully consumed, returns deque to pool, removes `SortedLongKeyMap` entry.
      - Level 2 (ask price 100.05): same process; fill at 100.05.
      - Level 3 (ask price 100.10): same; leavesQty reaches 0 — sweep terminates.
   c. Crossed-book guard: both sides checked → ok.
   d. Returns `resultList` with 6 events (2 per resting order × 3 levels).
5. `InstrumentProcessor` calls `routeEvent()` for each event, routing to the correct per-session SPSC queue using `orderId >> 48` as `sessionId`.
6. `StopList.checkTriggers(sweepHighPx=100.10, sweepLowPx=100.00)` — sells stops with `stopPrice ≤ 100.10` considered; assumes none triggered in this scenario.
7. `emitBookChangedIfNeeded()`: best ask changed → `MutableBookChanged` sent to market-data transport.
8. `lastAppliedSeqNo` updated.

### Scenario: Market Order — Partial Fill Then Book Exhausted (CANCEL mode)

1. Buy market order arrives (`orderType=MARKET`).
2. `REJECT_IF_EMPTY` check: `asks.isEmpty()` is false → proceed. Collar reference captured.
3. Sweep loop: fills 2 resting orders; opposite book exhausted mid-sweep; `leavesQty > 0`.
4. `noLiquidityMode=CANCEL`: residual `OrderEntry` is not placed on book. `OrderManager` sets `OrderState.status=CANCELLED`, emits `ExecType=Cancelled` with remaining `leavesQty`. `OrderState` returned to pool.
5. 5 fill events produced: 2 aggressive fills + 2 resting fills + 1 cancel of aggressive residual.

### Scenario: SMP — CANCEL_RESTING Mode

1. Aggressive buy at 100.00; resting sell at 100.00 from same account.
2. Before emitting a fill, `ClobMatchingEngine` checks SMP: `command.accountId() == entry.accountId()` and `smpMode=CANCEL_RESTING`.
3. Resting order cancelled: removes `OrderEntry` from asks, returns to pool, sets `OrderState.status=CANCELLED`, emits `ExecType=Cancelled` routed to resting order's session.
4. Sweep advances to next eligible resting order on asks; SMP re-evaluated.
5. If no more resting orders at a matching price, residual of aggressive order rests in bids per normal limit-order logic.

### Scenario: Cancel/Replace — Price Change (`RESET_ON_ANY_CHANGE` mode)

1. `CancelReplace` command arrives: `orderId=X`, new `price=101.00`, same `quantity`.
2. `OrderManager.process()`:
   a. Looks up `OrderState` by `orderId`; confirms `WORKING`.
   b. Emits `ExecType=Replace` event **before** any potential fill events (Rule 5 report ordering guarantee).
   c. Calls `engine.submit(command)` dispatched as `CANCEL_REPLACE`.
3. `ClobMatchingEngine.submit()` for `CANCEL_REPLACE`:
   a. Removes `OrderEntry` from bids at old price; returns entry to pool; if level empties, returns deque to pool.
   b. Checks price-level cap at new price level: if new price level would push bids above cap, reject and restore original order.
   c. `RESET_ON_ANY_CHANGE`: claims new `OrderEntry`; sets `entryNanos=nanoTime()` (new timestamp).
   d. Inserts at new price level (tail of `bids` at `price=101.00`).
   e. Checks if new price crosses opposite best: `101.00 >= asks.bestPrice()` → runs aggressive sweep if so.
   f. Crossed-book guard.
4. Fill events (if any from sweep) appended to `resultList` — after the Replace event already emitted in step 3.
5. `InstrumentProcessor` routes all events; emits `BookChanged` if best prices changed.

### Scenario: Pool Exhaustion — REJECT Policy

1. Inbound `NEW_ORDER`; `OrderStatePool.claim()` returns `null`.
2. `OrderManager.process()` detects exhaustion; `poolExhaustionPolicy=REJECT`.
3. Emits `ExecType=Rejected, OrdStatus=Rejected, OrdRejReason=0, Text="Order pool exhausted"`.
4. No `OrderEntry` is placed on the book; no pool entry consumed. Matching thread continues normally.

### Scenario: Price-Level Cap Exceeded

1. Inbound limit buy at a new price; `bids.levelCount() == maxPriceLevels` and new price is not an existing level.
2. `ClobMatchingEngine.submit()` detects level cap violation before any book modification.
3. Emits `ExecType=Rejected, OrdRejReason=99, Text="Price level limit reached — order rejected"`.
4. Book is unchanged.

---

## Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.matching.cancel-replace-priority` | enum | `RESET_ON_ANY_CHANGE` | `RESET_ON_ANY_CHANGE` or `PRESERVE_ON_DECREASE_ONLY` |
| `market.matching.self-match-prevention` | enum | `NONE` | `NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH` |
| `market.matching.self-match-prevention-key` | enum | `ACCOUNT` | `ACCOUNT` or `FIRM` |
| `market.matching.market-order-no-liquidity` | enum | `CANCEL` | `CANCEL`, `HOLD`, `REJECT_IF_EMPTY` |
| `market.matching.market-order-price-protection` | enum | `NONE` | `NONE` or `COLLAR` |
| `market.matching.market-order-collar.reference` | enum | `LAST_TRADE` | `LAST_TRADE` or `BEST_OPPOSITE`; required when COLLAR active |
| `market.matching.market-order-collar.width-bps` | int ≥ 1 | required when COLLAR | Collar band half-width in basis points; fails startup if 0 or absent when COLLAR active |
| `market.matching.order-state-pool-size` | int | `max(N×R, 10000)` | Pre-allocated pool for `OrderState` and `StopEntry`; `market.matching.order-pool-size` is a deprecated alias |
| `market.matching.pool-exhaustion-policy` | enum | `REJECT` | `REJECT` (clean rejection, thread continues) or `THROW` (halts instrument) |
| `market.matching.max-price-levels-per-instrument` | int ≥ 1 | `500` | Hard cap per side per instrument; `SortedLongKeyMap` pre-sized to this value |
| `market.matching.stop-cascade-depth-limit` | int ≥ 1 | `8` | Max recursive stop trigger depth per fill sweep |

---

## Error Handling

| Error Condition | Handling | Response |
|----------------|----------|----------|
| Crossed-book after `submit()` | `ClobMatchingEngine` throws `IllegalStateException` immediately; `InstrumentProcessor` propagates and logs FATAL | Instrument halts; operator intervention required; must never occur in correct operation |
| `OrderStatePool` exhaustion (`REJECT` policy) | `OrderManager` emits rejection; matching thread continues | `ExecType=Rejected, OrdRejReason=0, Text="Order pool exhausted"` |
| `OrderStatePool` exhaustion (`THROW` policy) | `OrderManager` throws `PoolExhaustedException`; `InstrumentProcessor` logs FATAL | Instrument halts |
| Price-level cap exceeded (Rule 12) | `ClobMatchingEngine` rejects before any book modification | `ExecType=Rejected, OrdRejReason=99, Text="Price level limit reached — order rejected"` |
| `COLLAR` mode — no reference price (cold start, empty book) | `ClobMatchingEngine` rejects market order | `ExecType=Rejected, OrdRejReason=0, Text="No reference price for collar"` |
| `COLLAR` mode — fill would breach band (partial sweep) | Sweep halts; remainder cancelled | `ExecType=Cancelled` with `CumQty=filled-so-far`, `LeavesQty=residual`; `LastPx=0`, `LastQty=0` |
| `REJECT_IF_EMPTY` mode — opposite book completely empty at submission | Market order rejected before entry | `ExecType=Rejected, OrdRejReason=0`; note: fires before collar check |
| `CANCEL_REPLACE` target not found or terminal | `OrderManager` emits rejection | `ExecType=Rejected` (session layer will map to `OrderCancelReject 35=9`) |
| `CANCEL_REPLACE` moves order to capped price level | `ClobMatchingEngine` rejects replace; restores original order at original position | `ExecType=Rejected, OrdRejReason=99` |
| Collar `width-bps=0` at startup | `MarketConfigValidator` fails startup | Descriptive error: `"Collar width-bps must be ≥ 1"` |
| `order-state-pool-size < N × max-resting-orders` | `MarketConfigValidator` emits WARN; startup continues | Log message with aggregate estimate and recommended minimum |
| `order-state-pool-size < max-resting-orders` | `MarketConfigValidator` fails startup | Descriptive error |

---

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) | Notes |
|-------|----------------------|-----------|-------|
| AC-CLOB-01 | `ClobMatchingEngine`, `OrderBook` | `submit()` — single-level fill path | Fill price = resting ask price (Rule 3) |
| AC-CLOB-02 | `ClobMatchingEngine`, `OrderBook`, `OrderState` | `submit()` — partial fill; `OrderEntry.quantity` decremented | Residual `OrderEntry` remains in book |
| AC-CLOB-03 | `ClobMatchingEngine`, `OrderBook` | `submit()` — multi-level sweep loop | Three fill events: one per resting order (Rule 7) |
| AC-CLOB-04 | `OrderBook`, `ArrayDeque` | FIFO dequeue order; `entryNanos` tiebreaker | Earliest `entryNanos` fills first at equal price |
| AC-CLOB-05 | `ClobMatchingEngine`, `OrderManager` | `noLiquidityMode=CANCEL`; `submit()` returns cancel event | `OrdStatus=Cancelled` |
| AC-CLOB-06 | `ClobMatchingEngine`, `OrderManager` | `noLiquidityMode=REJECT_IF_EMPTY`; empty check before sweep | `OrdStatus=Rejected` |
| AC-CLOB-07 | `ClobMatchingEngine` | Mid-sweep exhaustion under `CANCEL` mode | Fills produced, then cancel emitted for residual |
| AC-CLOB-08 | `ClobMatchingEngine`, `OrderBook` | `cancelReplacePriority=PRESERVE_ON_DECREASE_ONLY`; quantity decrease: in-place update, `entryNanos` preserved | Order stays at same position in `ArrayDeque` |
| AC-CLOB-09 | `ClobMatchingEngine`, `OrderBook` | `PRESERVE_ON_DECREASE_ONLY`; quantity increase: remove + re-insert at tail with new `entryNanos` | Order loses FIFO position |
| AC-CLOB-10 | `ClobMatchingEngine`, `OrderBook` | Price change: remove + re-insert at tail of new level | New `entryNanos` regardless of mode |
| AC-CLOB-11 | `ClobMatchingEngine`, `OrderBook` | `RESET_ON_ANY_CHANGE`; any change including decrease: remove + re-insert at tail | New `entryNanos` always |
| AC-CLOB-12 | `ClobMatchingEngine` | SMP `CANCEL_AGGRESSIVE`; `smpKey=ACCOUNT`; `accountId` match | Incoming order cancelled; resting untouched |
| AC-CLOB-13 | `ClobMatchingEngine`, `OrderManager` | SMP `CANCEL_RESTING`; cancel resting; advance to next | `ExecType=Cancelled` for resting order's session; sweep continues |
| AC-CLOB-14 | `ClobMatchingEngine` | SMP `CANCEL_BOTH`; both cancelled | Book unchanged after call |
| AC-CLOB-15 | `ClobMatchingEngine` | SMP `NONE`; same-account orders match | No SMP check taken |
| AC-CLOB-16 | `ClobMatchingEngine.priceMatches`, `processMarketOrder` | `COLLAR` mode; collar band check per fill; breach → cancel residual via terminal `emitCancelledEvent` from `processMarketOrder` (Phase 5.2 fix — formerly silently dropped) | Fill within band succeeds; first breach → cancel |
| AC-CLOB-17 | `ClobMatchingEngine.resolveCollarReference`, `resolveBestOpposite` | `COLLAR` cold start; `lastTradePx=0`; `collarReference=LAST_TRADE`; fall back to `bestOpposite` | Uses best ask as centre |
| AC-CLOB-FF-1 | `FatFingerSystemTest.marketBuyRejectedWhenAskOutsideCollar` | End-to-end: primer trade sets `lastTradePx`, ask outside band, market buy → Cancelled via terminal event | Cancelled with `CumQty=0` |
| AC-CLOB-FF-2 | `FatFingerSystemTest.marketBuyAllowedWithinCollar` | End-to-end: primer trade sets `lastTradePx`, ask within band, market buy → Filled at resting price | Filled with `LastPx` = ask |
| AC-CLOB-FF-3 | `FatFingerSystemTest.collarFallback_lastTradeUnavailable_usesBestOpposite` | End-to-end: no primer (`lastTradePx=0`), `LAST_TRADE` config falls through to `BEST_OPPOSITE`; first leg fills, post-fill `lastTradePx` collars second leg | Cancelled with `CumQty>0` |
| AC-CLOB-FF-4 | `FatFingerSystemTest.collarReject_whenNoReferencePriceAvailable` | Boundary documentation: with collar enabled but no opposite liquidity, the no-liquidity handler cancels the order (the priceMatches `REJECT` branch is unreachable through production config because `MarketProperties.MarketOrderCollar` only exposes `LAST_TRADE`/`BEST_OPPOSITE`) | Cancelled by no-liquidity path |
| AC-CLOB-18 | `ClobMatchingEngine`, `OrderBook` | Sweep loop: one event per resting `OrderEntry`, not per `SortedLongKeyMap` level | Verified by event count in resultList |
| AC-CLOB-19 | `ClobMatchingEngine` | Crossed-book guard after `submit()`; `bids.bestPrice() >= asks.bestPrice()` | Throws `IllegalStateException` |
| AC-CLOB-20 | `ClobMatchingEngine` | Fuzz sequences of submit/cancel/cancel-replace | Crossed-book guard never fires; property-based test |
| AC-CLOB-21 | `ClobMatchingEngine`, `InstrumentProcessor` | JMH benchmark on matching thread | ≥ 10,000 matched orders/second |
| AC-CLOB-22 | `ClobMatchingEngine` | `COLLAR` active; `lastTradePx=0`; opposite book empty → REJECT | `ExecType=Rejected, Text` contains "No reference price" |
| AC-CLOB-23 | `MarketConfigValidator` | `width-bps=0` and `COLLAR` → fail startup | Descriptive error before any matching starts |
| AC-CLOB-24 | `ClobMatchingEngine`, `MutableMatchingEvent` | `cumQty` accumulates across fills in sweep; `leavesQty` decremented per fill | Final fill: `leavesQty=0` |
| AC-CLOB-25 | `ClobMatchingEngine`, `OrderBook` | `bids.levelCount() == maxPriceLevels`; new price → reject | `OrdRejReason=99`; book unchanged |
| AC-CLOB-26 | `ClobMatchingEngine`, `OrderBook` | `CANCEL_REPLACE` to capped level → reject; original order restored | `OrdRejReason=99` |
| AC-CLOB-27 | `ClobMatchingEngine`, `OrderBook`, `OrderManager` | `CANCEL_REPLACE` to marketable price; Replace event emitted first; then fill events | Report ordering: Replace before fills |
| AC-CLOB-28 | `MarketConfigValidator`, `OrderStatePool` | `pool-size < N×R` → WARN logged; process starts | WARN message with estimate and recommendation |
| AC-CLOB-29 | `MarketConfigValidator` | `pool-size >= N×R` → no WARN | Verified by absence of WARN in log |
| AC-CLOB-30 | `OrderStatePool`, `OrderManager` | N sessions × max-resting-orders; all accepted | No exhaustion when pool sized to `N×R + margin` |

---

## Concurrency Notes

All state listed below is owned exclusively by the `matching-{N}` thread (T5). No locks, no CAS, no volatile reads are required on the matching hot path.

| Mutable State | Owner Thread | Sharing |
|--------------|-------------|---------|
| `OrderBook` (bids + asks `SortedLongKeyMap`) | `matching-{N}` | None |
| `StopList` (buy/sell indexes, `stopIndex`) | `matching-{N}` | None |
| `OrderManager.orderStates` (`LongHashMap`) | `matching-{N}` | None |
| `OrderManager.sessionOrders` | `matching-{N}` | None |
| `ClobMatchingEngine.resultList` | `matching-{N}` | None; cleared at start of each `submit()` |
| `ClobMatchingEngine.sweepHighPx/sweepLowPx` | `matching-{N}` | Read by same thread after `submit()` returns |
| `ClobMatchingEngine.lastTradePx` | `matching-{N}` | None; written by same thread after each fill |
| `OrderEntryPool`, `ArrayDequePool` | `matching-{N}` | None |
| `OrderStatePool` | `matching-{N}` | None |

**Queue crossing points (lock-free):**

- Inbound: `MpscArrayQueue<MatchingCommand>` (multiple session threads → one matching thread); no lock on fast path.
- Outbound per session: `SpscArrayQueue<MatchingEvent>` (one matching thread → one session thread); no lock.
- If `SpscArrayQueue.offer()` returns false (queue full), the matching thread drops the event, increments `matchingOutboundDrops` Agrona counter, and continues. It never blocks or spins.
- Off-path: `BookChanged` and audit events go to a separate queue; the matching thread does not block if the consumer is slow.

**Rule 13 — single implementation per JVM:** `InstrumentProcessor` is constructed with a single concrete `ClobMatchingEngine` type. Mixing implementations on the same JVM is not supported; JVM monomorphism optimizations assume a single concrete type per call site.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 002 — Order Lifecycle | `OrderManager` implements the lifecycle state machine (New → Partially Filled → Filled / Cancelled); CLOB engine produces fill events that `OrderManager` processes |
| Feature 003 — IOC and FOK Orders | IOC residual cancellation and FOK dry-run (`computeFillableQty()`) are implemented inside `OrderManager.process()` wrapping `ClobMatchingEngine.submit()` |
| Feature 005 — FIX Session | `FIXTranslator` produces `MatchingCommand` objects consumed by `InstrumentProcessor`; `ExecutionReportBuilder` consumes `MatchingEvent` objects produced by this feature |
| Feature 007 — Stop Order Trigger | `StopList.checkTriggers()` is called by `InstrumentProcessor` after every fill sweep; triggered stops are submitted as synthetic `MatchingCommand`s back through `ClobMatchingEngine.submit()` |
| Feature 008 — Cancel-on-Disconnect | `OrderManager.cancelAll(sessionId)` implements the `CANCEL_ALL` command path; BookChanged coalescing applies after all per-session cancels |
