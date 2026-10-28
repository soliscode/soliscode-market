# Feature Implementation Design: 016 — Market Phases and Auctions

> Source: docs/system-design/features/016-market-phases-auctions/
> Status: Design complete (requirements.md and design.md finalised; implementation pending)

---

## Summary

This feature extends the `InstrumentProcessor`-owned per-instrument state machine from its current set of trading states to the full 10-state lifecycle (CLOSED, PRE_OPEN, OPENING_AUCTION, CONTINUOUS, INTRADAY_AUCTION, PRE_CLOSE, CLOSING_AUCTION, POST_CLOSE, HALTED, SUSPENDED). It introduces four new classes in `market-matching` (`AuctionManager`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore`), a pluggable `AuctionStrategy` interface with two implementations, and extends `TradingScheduler` in `market-app` to drive the full daily lifecycle. The `PreTradeValidator` in `market-session` is extended to enforce the order-type compatibility table across all 10 states. All auction execution logic is synchronous on the matching thread with no new threads added.

The central design challenge is routing state-transition commands from the timer-driven `TradingScheduler` (running in `market-app` on a Spring scheduler thread) to each `InstrumentProcessor` (running on a `matching-{N}` thread) through the existing inbound MPSC queue without adding any coupling between `market-app` and the hot path data structures in `market-matching`.

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-api` | New interface and types | `AuctionStrategy` interface, `AuctionResult` record, `TradingState` enum (extended), `AuctionSubPhase` enum, `PostCloseMode` enum, `CircuitBreakerReference` enum |
| `market-matching` | New classes, modified classes | `AuctionManager`, `MaxVolumeAuctionStrategy`, `MaxVolumeMidpointAuctionStrategy`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore`; modified `InstrumentProcessor`, `InstrumentStateStore`, `OrderManager` |
| `market-session` | Modified class | `PreTradeValidator` — extended to enforce the 10-state order-type compatibility table (Rule PH-11) |
| `market-marketdata` | Modified class | `BookChangeConsumer` / `DepthCacheEntry` — extended to handle `TRADING_STATUS` field group updates on phase transitions; `TradingStatusWriter` is already defined in market-marketdata; it needs to receive phase-change events. Also: closing price publication as `MDEntryType=5` via `SessionStatsWriter` |
| `market-app` | Modified classes | `TradingScheduler` — extended to schedule all phases; `MarketProperties` — new nested `Schedule`, `Auction`, `CircuitBreaker` records; `MarketConfigValidator` — new validation rules; `TopologyAConfiguration` — wires new classes |

---

## SBE Wire Format Changes

### New command type: `StateTransition` (commandType=5)

A new `MatchingCommand.commandType` value is needed to carry phase-transition signals from `TradingScheduler` to `InstrumentProcessor` through the existing inbound MPSC queue. The current 72-byte `MatchingCommand` schema has seven bytes of padding (offsets 65–71); the new command type reuses this wire frame with no field additions.

| commandType value | Meaning |
|------------------|---------|
| 5 | StateTransition |

**commandType value note:** `commandType=5` is the canonical value for `StateTransition` as defined in the SBE field values table in `java-conventions.md` Appendix. Values 6, 7, and 8 are reserved for `KillSwitchSession`, `KillSwitchFirm`, and `KillSwitchAccount` respectively (Feature 020). There is no collision.

For a `StateTransition` command, the fields carry the following semantics:

| Field | Usage in StateTransition |
|-------|--------------------------|
| `commandType` | 5 |
| `instrumentId` | Target instrument (int32); `-1` = all instruments |
| `sessionId` | Unused (zero) |
| `orderId` | Packed encoding: upper 8 bits = target `TradingState` ordinal; next 8 bits = `AuctionSubPhase` ordinal (0=NONE, 1=COLLECTION, 2=UNCROSSING); lower 48 bits = unused (zero) |
| All other fields | Zero |

The `instrumentId = -1` convention allows `TradingScheduler` to submit a single `StateTransition` command that all `InstrumentProcessor` instances respond to for system-wide transitions (e.g. day-start PRE_OPEN). Per-instrument transitions send one command per instrument.

**SBE schema change:** Add `commandType=5` as a documented value. No new fields or layout changes are needed; the existing 72-byte frame is used. The SBE schema version increments from 0 to 1; the `<types>` block is unchanged.

### New event type: `PhaseChange` (eventType=4)

`InstrumentProcessor` emits a `PhaseChange` event after each state transition so the market data layer can update `TRADING_STATUS` and `SESSION_STATS` field groups. This reuses the existing 52-byte `MatchingEvent` schema.

| eventType value | Meaning |
|----------------|---------|
| 4 | PhaseChange |

For a `PhaseChange` event, the existing fields carry:

| Field | Usage in PhaseChange |
|-------|----------------------|
| `eventType` | 4 |
| `orderId` | `instrumentId` (int32 packed into low 32 bits) |
| `execType` | `TradingState` ordinal (uint8) |
| `fillPrice` | Closing price (int64 fixed-point × 10⁹); non-zero only when `execType` = CLOSING_AUCTION or POST_CLOSE ordinal, carrying the recorded official close price for `MDEntryType=5` publication |
| All other fields | Zero |

The market data layer's `BookChangeConsumer` already drains a separate SPSC queue for fill events and `PriceReference` events. It will also drain `PhaseChange` events from a dedicated small SPSC queue (one per instrument partition, capacity = 16, drop-on-full). The matching thread writes to this queue after emitting a state transition; the market data thread reads it and updates `DepthCacheEntry.tradingStatus` and `DepthCacheEntry.closePx`.

---

## New Classes

### `TradingState` (extended enum — `com.soliscode.market.api`)

The domain model already defines `TradingState` as a concept. This feature promotes it to a Java enum in `market-api` with all 10 values and helpers used by both the session layer (pre-trade enforcement) and the matching layer (auction dispatch).

```java
public enum TradingState {
    CLOSED,
    PRE_OPEN,
    OPENING_AUCTION,
    CONTINUOUS,
    INTRADAY_AUCTION,
    PRE_CLOSE,
    CLOSING_AUCTION,
    POST_CLOSE,
    HALTED,
    SUSPENDED;

    // True when the state permits resting limit orders (PRE_OPEN, PRE_CLOSE,
    // INTRADAY_AUCTION collection, CONTINUOUS, POST_CLOSE TRADE_AT_LAST)
    public boolean acceptsLimitOrders() { ... }

    // True when matching occurs (CONTINUOUS, POST_CLOSE TRADE_AT_LAST)
    public boolean matchingActive() { ... }

    // True during the uncrossing freeze (OPENING_AUCTION, CLOSING_AUCTION,
    // INTRADAY_AUCTION in UNCROSSING sub-phase)
    public boolean bookFrozen() { ... }
}
```

**Module:** `market-api`
**Dependencies:** None

---

### `AuctionSubPhase` (new enum — `com.soliscode.market.api`)

Distinguishes the two sub-phases of `INTRADAY_AUCTION` (and implicitly `OPENING_AUCTION`/`CLOSING_AUCTION` which are always in the UNCROSSING sub-phase).

```java
public enum AuctionSubPhase {
    NONE,        // Not in an auction state
    COLLECTION,  // Accepting limit orders; no matching
    UNCROSSING   // Book frozen; AuctionStrategy running
}
```

**Module:** `market-api`

---

### `PostCloseMode` (new enum — `com.soliscode.market.api`)

```java
public enum PostCloseMode {
    TRADE_AT_LAST,
    NO_ENTRY
}
```

**Module:** `market-api`

---

### `CircuitBreakerReference` (new enum — `com.soliscode.market.api`)

```java
public enum CircuitBreakerReference {
    LAST_AUCTION,
    LAST_TRADE
}
```

**Module:** `market-api`

---

### `AuctionStrategy` (new interface — `com.soliscode.market.api`)

Pluggable interface for all auction uncrossing logic. The same interface is used for OPENING_AUCTION, INTRADAY_AUCTION, and CLOSING_AUCTION.

```java
public interface AuctionStrategy {

    /**
     * Compute the uncrossing price and matching fill set from the current order book.
     * This method is read-only with respect to the book; the caller (AuctionManager)
     * applies the fills by issuing synthetic MatchingCommands.
     *
     * The strategy writes results into the caller-supplied {@code result} object.
     * {@code result.reset()} is called by AuctionManager before this method; the strategy
     * must not call reset() itself.
     *
     * @param bids  read-only view of bid side (SortedLongKeyMap<ArrayDeque<OrderEntry>>)
     * @param asks  read-only view of ask side
     * @param referencePrice  last trade price or prior close (fixed-point × 10⁹);
     *                        0 = unavailable (used for MIN_SURPLUS tie-breaking)
     * @param result  pre-allocated output holder owned by AuctionManager; strategy writes
     *                hasCrossing, auctionPrice, fills[0..fillCount-1] into this object.
     *                No allocation. Throws AuctionOverflowException if fillCount exceeds
     *                result.fills.length.
     */
    void uncross(OrderBook bids, OrderBook asks, long referencePrice, AuctionResult result);
}
```

**Module:** `market-api`
**Thread safety:** Single-threaded (called only from matching thread)
**Dependencies:** `OrderBook`, `AuctionResult`

---

### `AuctionResult` (new class — `com.soliscode.market.api`)

Pre-allocated, reusable output holder written by `AuctionStrategy.uncross()`. `AuctionManager` owns one `AuctionResult` instance per instrument, allocated at construction time; it is reused across all auction invocations. This satisfies N-03: the matching thread performs zero heap allocations during uncrossing.

```java
public final class AuctionResult {

    public static final int MAX_AUCTION_FILLS = 1024;   // configurable via market.auction.max-fills

    public boolean hasCrossing;
    public long    auctionPrice;                        // fixed-point × 10⁹; 0 if hasCrossing=false
    public final AuctionFill[] fills;                   // pre-allocated; valid entries: [0, fillCount)
    public int     fillCount;

    /** Construct once at AuctionManager init; fills array is allocated here. */
    public AuctionResult(int maxFills) {
        this.fills = new AuctionFill[maxFills];
        for (int i = 0; i < maxFills; i++) {
            this.fills[i] = new AuctionFill();
        }
    }

    /** Reset before each uncross call — O(1), no allocation. */
    public void reset() {
        hasCrossing  = false;
        auctionPrice = 0L;
        fillCount    = 0;
    }
}

public final class AuctionFill {
    public long aggressorOrderId;   // order consuming the resting order
    public long restingOrderId;
    public long fillQuantity;
}
```

**Module:** `market-api`
**Allocation contract:** `AuctionResult` and all `AuctionFill` instances are allocated once at `AuctionManager` construction. No allocation occurs on `uncross()` calls at runtime. The `fills` array is written in-place; `fillCount` tracks the number of valid entries.

**Max fills bound:** The `MAX_AUCTION_FILLS` constant bounds the fills array. An auction with more crossing order pairs than `MAX_AUCTION_FILLS` is a configuration error; `AuctionStrategy.uncross()` must throw `AuctionOverflowException` (a pre-allocated singleton, raised only in misconfiguration scenarios) if the bound is exceeded. `market.auction.max-fills` defaults to 1024 and must be set ≥ the maximum expected order book depth for instruments using auction phases.

---

### `AuctionManager` (new class — `com.soliscode.market.matching`)

Orchestrates the auction lifecycle for a single instrument. Owned by `InstrumentProcessor`. Invoked synchronously on the matching thread when the instrument transitions to an uncrossing phase.

```java
public class AuctionManager {

    AuctionManager(
        AuctionStrategy strategy,
        ClosingPriceStore closingPriceStore,
        int instrumentId,
        int maxAuctionFills            // from market.auction.max-fills; default 1024
    )
    // Constructed with: this.result = new AuctionResult(maxAuctionFills)
    // One AuctionResult (and its fills array) allocated here; zero allocation on uncross calls.

    /**
     * Execute the uncrossing. Called by InstrumentProcessor after the state transitions
     * to OPENING_AUCTION, CLOSING_AUCTION, or INTRADAY_AUCTION(UNCROSSING).
     *
     * Steps:
     *   1. Call result.reset() on the pre-allocated AuctionResult
     *   2. Call strategy.uncross(bids, asks, referencePrice, result) — writes into result
     *   3. If hasCrossing: for each AuctionFill in result.fills[0..fillCount-1], synthesise a
     *      MatchingCommand(CANCEL_REPLACE) with quantity=fillQty and price=auctionPrice
     *      and submit to engine (produces fill events)
     *   4. If auctionType == CLOSING: record auctionPrice in ClosingPriceStore
     *   5. If hasCrossing: record auctionPrice as lastTradePx in ClobMatchingEngine
     *   6. Produce BookChanged event (book state changed by fills)
     *   7. Produce PhaseChange event (for market data layer — trading status update)
     *   8. Return auction price (0 if no crossing) for stop trigger evaluation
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
**Dependencies:** `AuctionStrategy`, `ClosingPriceStore`, `ClobMatchingEngine`, `OrderBook`, `MatchingEvent`, `AuctionResult`

**Allocation contract (N-03):** `AuctionResult` and all `AuctionFill` instances are allocated once at `AuctionManager` construction. `runAuction()` performs zero heap allocations: `result.reset()` is O(1) and writes only scalar fields; `strategy.uncross()` writes into the pre-allocated `fills[]` array in-place. The matching thread remains allocation-free during uncrossing.

---

### `MaxVolumeAuctionStrategy` (new class — `com.soliscode.market.matching`)

Default `AuctionStrategy` implementation. Implements Rule AU-2.

```java
public class MaxVolumeAuctionStrategy implements AuctionStrategy {

    /**
     * Algorithm:
     *   1. Build a price ladder spanning from bestBid down to bestAsk
     *      (or best available) containing cumulative buy and sell volume at each level.
     *   2. For each candidate price P:
     *        executableVolume(P) = min(cumBuyVolumeAtOrAbove(P), cumSellVolumeAtOrBelow(P))
     *   3. Select maxVolume = max over all P of executableVolume(P)
     *   4. Among candidates with executableVolume == maxVolume:
     *      a. Minimum surplus: |cumBuy - cumSell| at that price
     *      b. If still tied: closest to referencePrice
     *      c. If still tied: higher price (buy-side bias)
     *   5. Produce fill set: match orders in FIFO (price-time) order at the selected price
     */
    @Override
    public void uncross(OrderBook bids, OrderBook asks, long referencePrice, AuctionResult result) { ... }
}
```

**Module:** `market-matching`
**State:** Stateless; single instance per instrument partition (or shared if single-threaded access is guaranteed).

---

### `MaxVolumeMidpointAuctionStrategy` (new class — `com.soliscode.market.matching`)

Alternative `AuctionStrategy` implementing Rule AU-3.

```java
public class MaxVolumeMidpointAuctionStrategy implements AuctionStrategy {

    /**
     * Same volume maximization as MaxVolumeAuctionStrategy.
     * Tie-breaking: midpoint of the contiguous range of prices that all yield
     * the same maximum executable volume, rounded to the instrument's tick
     * (nearest tick, ties to the lower price; ADR 046).  No reference price needed.
     */
    @Override
    public AuctionResult uncross(SortedLongKeyMap<ArrayDeque<?>> bids, SortedLongKeyMap<ArrayDeque<?>> asks,
                                 long referencePrice, long tick) { ... }
}
```

`AuctionManager` passes the instrument's tick to `AuctionStrategy.uncross(bids, asks, referencePrice, tick)` (T-0290); the default method ignores it, so only a strategy that derives a price needs it.

**Module:** `market-matching`

---

### `CircuitBreakerMonitor` (new class — `com.soliscode.market.matching`)

Called by `InstrumentProcessor` after each fill sweep. Checks fill prices against the configured band and sets a flag that triggers the post-sweep transition to `INTRADAY_AUCTION`.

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
     *
     * @param fillPrice     price of the triggering fill (fixed-point × 10⁹)
     * @param referencePrice current reference price (last auction or last trade)
     * @param intradayAuctionCount  count of intraday auctions already run today
     * @param lastAuctionEndNanos   System.nanoTime() of last auction completion; 0=none
     * @return true if the instrument should transition to INTRADAY_AUCTION;
     *         false otherwise
     */
    boolean checkFill(long fillPrice, long referencePrice,
                      int intradayAuctionCount, long lastAuctionEndNanos)

    /**
     * Notify the monitor that an intraday auction completed.
     * Records lastAuctionEndNanos for cooldown evaluation.
     */
    void onAuctionCompleted(long completionNanos)

    /**
     * Update the reference price used for band evaluation.
     * Called after each auction price is established and (if referenceType=LAST_TRADE)
     * after each fill.
     */
    void updateReferencePrice(long price)

    /**
     * Check whether the daily intraday cap is reached.
     * When the cap is reached, a circuit breaker trigger causes HALTED (not INTRADAY_AUCTION).
     */
    boolean isCapReached(int intradayAuctionCount)
}
```

**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread only)
**State:**

```java
private final CircuitBreakerReference referenceType;
private final long thresholdBps;
private final long cooldownNanos;   // cooldownSeconds * 1_000_000_000L
private final int  maxIntradayAuctions;
private long  referencePrice;       // fixed-point × 10⁹; updated on auction/fill
private long  lastAuctionEndNanos;  // System.nanoTime() at last auction completion
```

---

### `PostCloseManager` (new class — `com.soliscode.market.matching`)

Enforces POST_CLOSE order validation when mode is `TRADE_AT_LAST`. Called by `InstrumentProcessor` before delegating to `OrderManager` when the instrument is in POST_CLOSE state.

```java
public class PostCloseManager {

    PostCloseManager(ClosingPriceStore closingPriceStore)

    /**
     * Validate an inbound order command against POST_CLOSE rules.
     *
     * @return true if the order should proceed to OrderManager;
     *         false if it was rejected (rejection event already placed in outEvents)
     */
    boolean validateOrder(
        MatchingCommand command,
        int instrumentId,
        PostCloseMode mode,
        List<MatchingEvent> outEvents   // pre-allocated output list
    )
}
```

**Module:** `market-matching`
**Logic:** Reads `ClosingPriceStore.getClosingPrice(instrumentId)`. If `mode == TRADE_AT_LAST` and `command.price() != closingPrice`: produce `ExecType=REJECTED`, `OrdRejReason=2`, `Text="POST_CLOSE: only closing price accepted"` into `outEvents` and return false. If `mode == NO_ENTRY`: produce rejection for all order types and return false.

---

### `ClosingPriceStore` (new class — `com.soliscode.market.matching`)

Records and retrieves the official closing price per instrument.

```java
public class ClosingPriceStore {

    ClosingPriceStore(int maxInstruments)   // pre-allocates long[] of size maxInstruments

    /** Record the official closing price after a CLOSING_AUCTION. */
    void setClosingPrice(int instrumentId, long price)

    /** Returns the recorded closing price; 0 if none recorded today. */
    long getClosingPrice(int instrumentId)

    /** Reset all prices (called at start of each trading day). */
    void resetAll()
}
```

**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread)
**State:**

```java
private final long[] closingPrices;   // index = instrumentId; pre-allocated
```

---

### `InstrumentStateStore` (new class — `com.soliscode.market.matching`)

Central store for per-instrument trading state, sub-phase, and daily intraday auction count. Each `InstrumentProcessor` holds one `InstrumentStateStore` per managed instrument.

```java
public class InstrumentStateStore {

    InstrumentStateStore(int instrumentId, TradingState initialState)

    TradingState getState()
    AuctionSubPhase getSubPhase()
    int getIntradayAuctionCount()

    /**
     * Transition to new state; validate the transition is legal.
     * Returns false and logs WARN if the transition is invalid (instrument stays in current state).
     */
    boolean transition(TradingState newState, AuctionSubPhase subPhase)

    /** Increment intraday auction count; called when an intraday auction begins. */
    void incrementIntradayAuctionCount()

    /** Reset daily counters; called at CLOSED → PRE_OPEN transition. */
    void resetDailyCounters()
}
```

**Valid state transitions (from system-design Rule PH-1 state diagram and Rule AD-13):**

| Current State | Valid Targets | Notes |
|---------------|--------------|-------|
| `CLOSED` | `PRE_OPEN` | Scheduled only |
| `PRE_OPEN` | `OPENING_AUCTION`, `CONTINUOUS`, `HALTED`, `SUSPENDED` | OPENING_AUCTION if auction-open enabled; otherwise direct to CONTINUOUS |
| `OPENING_AUCTION` | `CONTINUOUS`, `SUSPENDED` | CONTINUOUS after uncross completes; SUSPEND aborts uncross |
| `CONTINUOUS` | `INTRADAY_AUCTION`, `PRE_CLOSE`, `HALTED`, `SUSPENDED` | INTRADAY_AUCTION only from CONTINUOUS (Rule PH-5) |
| `INTRADAY_AUCTION` | `CONTINUOUS`, `HALTED`, `SUSPENDED` | CONTINUOUS after uncross completes |
| `PRE_CLOSE` | `CLOSING_AUCTION`, `HALTED`, `SUSPENDED` | |
| `CLOSING_AUCTION` | `POST_CLOSE`, `SUSPENDED` | SUSPEND aborts uncross; HALT not permitted (uncross must complete) |
| `POST_CLOSE` | `CLOSED`, `HALTED`, `SUSPENDED` | |
| `HALTED` | `CONTINUOUS`, `INTRADAY_AUCTION`, `SUSPENDED` | Operator resume |
| `SUSPENDED` | `HALTED` | Always returns to HALTED; operator then resumes |

All other transitions return `false` and log WARN. `AdminCommandProcessor` maps a failed `transition()` to `AdminResponse(INVALID_STATE)`.

**Intraday auction CONTINUOUS-only enforcement (Rule PH-5):** Intraday auctions may only be triggered from `CONTINUOUS`. All three trigger sources (circuit breaker, scheduled time, operator command) are validated:
- **Circuit breaker:** `InstrumentProcessor` checks `stateStore.getState() == CONTINUOUS` before calling `cbMonitor.checkFill()` (line 514)
- **Scheduled time:** `TradingScheduler` checks `stateStore.getState() == CONTINUOUS` before emitting a `StateTransition(INTRADAY_AUCTION)` command. If not CONTINUOUS, the scheduled trigger is silently skipped
- **Operator command:** `AdminCommandProcessor` delegates to `InstrumentStateStore.transition()` which rejects CONTINUOUS → INTRADAY_AUCTION if current state is not CONTINUOUS

**Daily intraday auction cap enforcement:** When `InstrumentStateStore.getIntradayAuctionCount() >= maxIntradayAuctions`:
- Circuit breaker triggers → `HALTED` instead of `INTRADAY_AUCTION`
- Scheduled triggers → silently skipped (same as circuit breaker)
- Operator triggers → **bypass the cap** (Rule PH-5 edge case). Operators may always trigger an auction regardless of cap. The cap constrains only automated triggers

**Timer/command collision priority:** If a timer event (e.g., scheduled close) and a manual phase-transition command (e.g., operator halt) are both pending at the same instant, the manual command takes precedence. This is enforced by the sequencer: operator commands and scheduled commands both flow through the sequencer, and whichever is sequenced first is applied. The second command sees the updated state and either succeeds or returns `INVALID_STATE`.

**Module:** `market-matching`
**Thread safety:** Single-threaded (matching thread)

---

## Modified Classes

### `InstrumentProcessor` (`com.soliscode.market.matching`)

This is the primary recipient of the new functionality. Key changes:

**New fields:**

```java
private final InstrumentStateStore stateStore;       // per-instrument state
private final AuctionManager       auctionManager;   // per-instrument auction runner
private final CircuitBreakerMonitor cbMonitor;       // may be null if CB disabled
private final PostCloseManager     postCloseManager; // may be null if POST_CLOSE disabled
private final ClosingPriceStore    closingPriceStore;
private final PostCloseMode        postCloseMode;
private       boolean              circuitBreakerPendingTransition; // set during sweep
private       long                 collectionTimerDeadlineNanos;    // INTRADAY collection end
```

**Modified `processCommand()` logic:**

1. **StateTransition dispatch** (commandType=5): decode `TradingState` and `AuctionSubPhase` from `orderId` field. If `instrumentId == -1` or matches this processor's instrument, call `handleStateTransition(targetState, subPhase)`.

2. **Pre-order state guard**: before passing a command to `OrderManager`, check `stateStore.getState()` and `stateStore.getSubPhase()`. If the book is frozen (`bookFrozen()`) or the order type is not permitted for the current state, produce a rejection event directly without calling `OrderManager`. This is a secondary guard; the primary enforcement is in `PreTradeValidator`. The matching-layer guard catches commands that slipped through (e.g., race between state transition and command arrival).

3. **Circuit breaker check**: after each fill sweep completes (after `StopList.checkTriggers()` returns), if `cbMonitor != null` and `stateStore.getState() == CONTINUOUS`:
   - Call `cbMonitor.checkFill(fillPx, ...)` for each fill price in the sweep.
   - If triggered: set `circuitBreakerPendingTransition = true`; cancel any unfilled residual on the aggressor order; then (after `submit()` returns) call `handleStateTransition(INTRADAY_AUCTION, COLLECTION)` if cap not reached, else `handleStateTransition(HALTED, NONE)`.

4. **Collection timer check**: added to the poll loop. If `stateStore.getState() == INTRADAY_AUCTION && stateStore.getSubPhase() == COLLECTION && System.nanoTime() >= collectionTimerDeadlineNanos`: call `handleStateTransition(INTRADAY_AUCTION, UNCROSSING)` to freeze the book and run the uncross. The collection timer fires from `TradingScheduler` via a `StateTransition` command; this in-processor check is a fallback guard for timer precision and ensures the matching thread applies the transition.

5. **POST_CLOSE validation**: if `stateStore.getState() == POST_CLOSE` and `commandType == NEW_ORDER`: delegate to `postCloseManager.validateOrder()` before calling `OrderManager`.

**New method `handleStateTransition(TradingState target, AuctionSubPhase subPhase)`:**

```
switch target:
  case OPENING_AUCTION, CLOSING_AUCTION:
    stateStore.transition(target, UNCROSSING)
    auctionPrice = auctionManager.runAuction(auctionType, bids, asks, engine, refPrice, events)
    if auctionPrice > 0: checkStopTriggers(auctionPrice, auctionPrice)
    stateStore.transition(CONTINUOUS, NONE)              // OPENING_AUCTION
    // or:
    stateStore.transition(POST_CLOSE, NONE)              // CLOSING_AUCTION
    emitPhaseChange(instrumentId, stateStore.getState(), closingPriceStore.getClosingPrice(id))
    emitBookChanged()

  case INTRADAY_AUCTION(COLLECTION):
    stateStore.transition(INTRADAY_AUCTION, COLLECTION)
    stateStore.incrementIntradayAuctionCount()
    collectionTimerDeadlineNanos = System.nanoTime() + collectionSeconds * 1_000_000_000L
    emitPhaseChange(instrumentId, INTRADAY_AUCTION, 0)

  case INTRADAY_AUCTION(UNCROSSING):
    stateStore.transition(INTRADAY_AUCTION, UNCROSSING)
    auctionPrice = auctionManager.runAuction(INTRADAY, bids, asks, engine, refPrice, events)
    if auctionPrice > 0: checkStopTriggers(auctionPrice, auctionPrice)
    cbMonitor.onAuctionCompleted(System.nanoTime())
    stateStore.transition(CONTINUOUS, NONE)
    emitPhaseChange(instrumentId, CONTINUOUS, 0)
    emitBookChanged()

  case POST_CLOSE:
    stateStore.transition(POST_CLOSE, NONE)
    emitPhaseChange(instrumentId, POST_CLOSE, closingPriceStore.getClosingPrice(id))

  case CLOSED:
    cancelAllRestingOrders()    // POST_CLOSE wind-down
    stateStore.transition(CLOSED, NONE)
    stateStore.resetDailyCounters()
    closingPriceStore.resetAll()
    emitPhaseChange(instrumentId, CLOSED, 0)

  case HALTED, SUSPENDED, PRE_OPEN, PRE_CLOSE, CONTINUOUS:
    stateStore.transition(target, NONE)
    emitPhaseChange(instrumentId, target, 0)
```

**Stop trigger on auction price** (Rule PH-3 / Rule PH-5): after `auctionManager.runAuction()` returns a non-zero `auctionPrice`, call `StopList.checkTriggers(auctionPrice, auctionPrice)`. Buy stops with `stopPrice <= auctionPrice` and sell stops with `stopPrice >= auctionPrice` are triggered. Triggered stops enter the book as synthetic commands, but since the instrument is transitioning to CONTINUOUS immediately after, they will match normally. `checkTriggers` is already cascade-depth-limited.

**POST_CLOSE wind-down** (`cancelAllRestingOrders()`): when transitioning to CLOSED from POST_CLOSE, cancel all resting orders by calling `orderManager.cancelAll(-1, engine, stopList, events)` where `-1` is a sentinel meaning "all sessions". This reuses the existing `cancelAll` infrastructure.

---

### `OrderManager` (`com.soliscode.market.matching`)

**Change:** Add overload of `cancelAll` that accepts `sessionId = -1` as a sentinel to cancel all resting orders regardless of session. This is needed for POST_CLOSE wind-down. Existing `cancelAll(sessionId, ...)` semantics are unchanged for CoD.

```java
// Existing method signature:
void cancelAll(int sessionId, ClobMatchingEngine engine, StopList stopList, List<MatchingEvent> out)

// Behavior change only: if sessionId == ALL_SESSIONS_SENTINEL (-1),
// iterate all entries in orderStates map and cancel each.
static final int ALL_SESSIONS_SENTINEL = -1;
```

---

### `PreTradeValidator` (`com.soliscode.market.session`)

**Change:** Extend the pre-trade validation rule chain to enforce Rule PH-11 (order-type compatibility table). This plugs into the existing `market.pre-trade.market-phase-enforcement` guard point (Feature 004, Rule I-2), replacing the previous 2-state table with the 10-state table.

The validator reads the current `TradingState` for the instrument from a `MarketStateStore` (see below) and applies the compatibility table before all other validation rules, consistent with the existing enforcement ordering.

The check is a single table lookup: `PHASE_ENFORCEMENT_TABLE[tradingState.ordinal()][orderTypeCategory]` where `orderTypeCategory` is one of {MARKET, IOC_FOK, LIMIT, STOP, CANCEL, CANCEL_REPLACE}. The table is a static pre-computed `boolean[][]` (6 × 10). Lookup is O(1), allocation-free.

**Rejection message**: `OrdRejReason=2`, `Text="Order type not permitted in current market phase"` for all violations except OPENING_AUCTION and CLOSING_AUCTION uncrossing, which use `OrdRejReason=2`, `Text="Instrument in auction uncrossing"`.

**New dependency on `MarketStateStore`**: `PreTradeValidator` needs to read per-instrument `TradingState`. This is introduced as a new interface in `market-api` so `market-session` has no compile-time dependency on matching-layer classes.

---

### `MarketStateStore` (new interface — `com.soliscode.market.api`)

Provides read-only access to per-instrument trading state for use by the session layer.

```java
public interface MarketStateStore {
    TradingState getTradingState(int instrumentId);
}
```

**Module:** `market-api`

**In Topology A**: `market-app` wires a `SharedMarketStateStore` (concrete class in `market-app`) that is written by `InstrumentProcessor` (via `InstrumentStateStore`) and read by `PreTradeValidator`. Access is a plain `volatile TradingState[]` array: `InstrumentProcessor` writes with `VarHandle` release semantics after each state transition; `PreTradeValidator` reads with acquire semantics. No locking. One slot per instrument (indexed by `instrumentId`).

**In Topology B/C**: same `SharedMarketStateStore` is used; the per-instrument write from the matching process is replaced by a dedicated `PhaseChange` event consumer in the session process that updates the store when it receives `eventType=4` (PhaseChange) events from the event log.

**State:**

```java
// In market-app (Topology A)
public class SharedMarketStateStore implements MarketStateStore {
    private final TradingState[] states;   // indexed by instrumentId
    // written by matching thread via VarHandle.setRelease()
    // read by session thread via VarHandle.getAcquire()
}
```

**Note on coupling:** `SharedMarketStateStore` lives in `market-app`, not in `market-session` or `market-matching`. Both layers depend on the `MarketStateStore` interface from `market-api`. This preserves layer isolation.

---

### `TradingScheduler` (`com.soliscode.market.app`)

**Change:** The existing `TradingScheduler` manages only `marketOpen()` and `marketClose()` with two `@Scheduled` cron tasks. This feature expands it to manage the full daily lifecycle.

For each configured instrument (or globally when `instrumentId=-1` is used):

| Schedule event | Target state | `StateTransition` command details |
|---------------|-------------|-----------------------------------|
| `pre-open-time` | PRE_OPEN | instrumentId=-1, target=PRE_OPEN |
| `open-time` (if `auction-open=false`) | CONTINUOUS | instrumentId=-1, target=CONTINUOUS |
| `open-time` (if `auction-open=true`) | OPENING_AUCTION | instrumentId=-1, target=OPENING_AUCTION, subPhase=UNCROSSING |
| `intraday-auction-times[]` | INTRADAY_AUCTION | instrumentId=-1, target=INTRADAY_AUCTION, subPhase=COLLECTION |
| `pre-close-time` | PRE_CLOSE | instrumentId=-1, target=PRE_CLOSE |
| `close-time` | CLOSING_AUCTION | instrumentId=-1, target=CLOSING_AUCTION, subPhase=UNCROSSING |
| `post-close-seconds` after close | CLOSED | instrumentId=-1, target=CLOSED |

`TradingScheduler` submits `StateTransition` commands via the existing `SessionDispatcher` → `MpscArrayQueue` path. It does **not** call matching-layer code directly and does **not** bypass the sequencer.

**Sequencer routing of `StateTransition` (CF-07):** In all topologies, `StateTransition` commands follow the same routing path as any other `MatchingCommand`:

- **Topology A:** The Spring cron thread calls `SessionDispatcher`, which enqueues the encoded command into the shared `MpscArrayQueue`. The `EmbeddedSequencer` assigns a sequence number inline. The `MdSbeInstrumentRouter` reads the command and routes it to the owning `InstrumentProcessor`.
- **Topology B/C:** The Spring cron thread enqueues the command into the `MpscArrayQueue`. The `SequencerProcessor` drains the queue, assigns a monotonic sequence number, and appends the frame to the durable command log (Chronicle Queue). The matching layer's `SequencerLogTransport` tails the log and delivers the command to `InstrumentProcessor` in sequence order.

In no topology does `TradingScheduler` call `InstrumentProcessor` or any matching-layer class directly. The sequencer is not bypassed. This guarantees that all replicas (primary and standby) see the state transition at the same sequence number, ensuring deterministic replay.

`StateTransition` commands are pre-allocated at startup (pool of one per scheduled event type, per-instrument); no allocation on the scheduling thread.

**Collection timer for INTRADAY_AUCTION**: the collection-phase duration timer fires a second `StateTransition` command (`target=INTRADAY_AUCTION, subPhase=UNCROSSING`) after `intraday-collection-seconds`. `TradingScheduler` uses a `ScheduledExecutorService` with a single thread to fire this one-shot delay. This is acceptable because the matching thread independently enforces the collection deadline from `collectionTimerDeadlineNanos` (see `InstrumentProcessor` above); the `TradingScheduler` timer is the primary trigger, and the `InstrumentProcessor` guard is the fallback.

**POST_CLOSE window timer**: managed identically to the collection timer using a one-shot `ScheduledExecutorService` delay of `post-close-seconds`.

**Operator-triggered transitions**: forwarded from the Operator Admin API (Feature 021) as `StateTransition` commands submitted through the same path. `TradingScheduler` exposes a `triggerTransition(int instrumentId, TradingState target)` method that operator commands invoke.

**`@Scheduled` method count**: the number of cron-expression methods in `TradingScheduler` grows to 5–7 depending on configured times. All cron expressions are dynamically constructed from `MarketProperties.Schedule` at startup and bound via `@Scheduled(cron = "...", zone = "...")` using `configureTasks(ScheduledTaskRegistrar)` from `SchedulingConfigurer`.

---

### `MarketProperties` (`com.soliscode.market.app`)

**Change:** Add three new nested records to support Feature 016 configuration:

```java
public record MarketProperties(
    // ... existing fields ...
    Schedule schedule,
    Auction auction,
    CircuitBreaker circuitBreaker
) {

    public record Schedule(
        String preOpenTime,                // "HH:mm"
        String openTime,                   // "HH:mm"
        boolean auctionOpen,               // default false
        List<String> intradayAuctionTimes, // list of "HH:mm"
        String preCloseTime,               // "HH:mm"
        String closeTime,                  // "HH:mm"
        PostCloseMode postCloseMode,       // TRADE_AT_LAST | NO_ENTRY
        int postCloseSeconds               // default 600
    ) {}

    public record Auction(
        AuctionStrategyType strategy,      // MAX_VOLUME | MAX_VOLUME_MIDPOINT
        int intradayCollectionSeconds      // default 300
    ) {}

    public record CircuitBreaker(
        boolean enabled,                   // default false
        CircuitBreakerReference reference, // LAST_AUCTION | LAST_TRADE
        int thresholdBps,                  // required if enabled
        int cooldownSeconds                // default 60
    ) {}
}
```

`InstrumentConfig` (already exists) gains two new optional fields:

```java
public record InstrumentConfig(
    // ... existing fields ...
    AuctionStrategyType auctionStrategy,   // per-instrument override; null = global default
    int maxIntradayAuctions                // 0 = unlimited (default)
) {}
```

`AuctionStrategyType` is a new enum in `market-api`:

```java
public enum AuctionStrategyType { MAX_VOLUME, MAX_VOLUME_MIDPOINT }
```

---

### `MarketConfigValidator` (`com.soliscode.market.app`)

**New validation rules** added to the existing batch:

| Constraint | Condition | Error |
|-----------|-----------|-------|
| Circuit breaker threshold | `circuit-breaker.enabled=true` and `threshold-bps < 1` | `"circuit-breaker.threshold-bps must be ≥ 1 when circuit breaker is enabled"` |
| Circuit breaker cooldown | `circuit-breaker.enabled=true` and `cooldown-seconds < 0` | `"circuit-breaker.cooldown-seconds must be ≥ 0"` |
| Post-close seconds | `post-close-seconds < 0` | `"post-close-seconds must be ≥ 0"` |
| Intraday collection seconds | `intraday-collection-seconds < 1` | `"intraday-collection-seconds must be ≥ 1"` |
| Time ordering | `open-time` must be after `pre-open-time`; `pre-close-time` after `open-time`; `close-time` after `pre-close-time` | Descriptive error with the conflicting pair |
| Intraday auction times in range | Each `intraday-auction-times` entry must be after `open-time` and before `pre-close-time` | Descriptive error with the offending time |
| Per-instrument max-intraday-auctions | `max-intraday-auctions < 0` | `"max-intraday-auctions must be ≥ 0 (0 = unlimited)"` |

---

### `TopologyAConfiguration` (`com.soliscode.market.app`)

**Change:** Construct and wire the new classes:

- `ClosingPriceStore` (single instance per JVM, shared across all `InstrumentProcessor`s — safe because each instrument's closing price slot is only written by its owning matching thread, and the store is indexed by `instrumentId`)
- `InstrumentStateStore` (one per instrument)
- `AuctionManager` (one per instrument): strategy resolved from per-instrument config or global default; both strategy implementations are stateless so they can be singletons
- `MaxVolumeAuctionStrategy` (singleton bean)
- `MaxVolumeMidpointAuctionStrategy` (singleton bean)
- `CircuitBreakerMonitor` (one per instrument, or null if `circuit-breaker.enabled=false`)
- `PostCloseManager` (one per instrument)
- `SharedMarketStateStore` (singleton, injected into `PreTradeValidator` and written by `InstrumentProcessor`)

Pass `AuctionManager`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore`, `InstrumentStateStore`, and `SharedMarketStateStore` into `InstrumentProcessor` constructor.

---

## Data Flow

### Scenario: Full Daily Lifecycle — Scheduled Phase Transitions

```
TradingScheduler (Spring cron thread)
  |-- 09:00: fire PRE_OPEN
  |   submits StateTransition(instrumentId=-1, target=PRE_OPEN)
  |   → MpscArrayQueue (inbound command queue)
  |   → InstrumentProcessor.processCommand()
  |   → InstrumentStateStore.transition(PRE_OPEN, NONE)
  |   → emitPhaseChange(id, PRE_OPEN, 0) → PhaseChange SPSC queue → md-consumer
  |
  |-- 09:30: fire OPENING_AUCTION (if auction-open=true)
  |   submits StateTransition(target=OPENING_AUCTION, subPhase=UNCROSSING)
  |   → InstrumentProcessor.handleStateTransition(OPENING_AUCTION, UNCROSSING)
  |   → InstrumentStateStore.transition(OPENING_AUCTION, UNCROSSING)
  |   → AuctionManager.runAuction(OPENING, bids, asks, engine, refPrice, events)
  |     → MaxVolumeAuctionStrategy.uncross(bids, asks, refPrice) → AuctionResult
  |     → for each AuctionFill: engine.submit(syntheticMatchCommand) → fill events
  |     → ClosingPriceStore: not updated (only CLOSING updates store)
  |     → ClobMatchingEngine.setLastTradePx(auctionPrice)
  |   → StopList.checkTriggers(auctionPrice, auctionPrice)
  |   → InstrumentStateStore.transition(CONTINUOUS, NONE)
  |   → emitBookChanged() → md-consumer
  |   → emitPhaseChange(id, CONTINUOUS, 0) → md-consumer
  |
  |-- 16:00: fire CLOSING_AUCTION
      submits StateTransition(target=CLOSING_AUCTION, subPhase=UNCROSSING)
      → AuctionManager.runAuction(CLOSING, ...)
      → ClosingPriceStore.setClosingPrice(id, auctionPrice)
      → InstrumentStateStore.transition(POST_CLOSE, NONE)
      → emitPhaseChange(id, POST_CLOSE, auctionPrice)  ← carries closing price for MDEntryType=5
```

### Scenario: Circuit Breaker Trigger During Sweep

```
ClobMatchingEngine.submit() (matching thread, inside InstrumentProcessor)
  Fill at price P occurs
  → InstrumentProcessor: cbMonitor.checkFill(P, referencePrice, count, lastAuctionNanos)
    → P breaches band: returns true
    → circuitBreakerPendingTransition = true
    → continue sweep (do not interrupt mid-fill)
  Sweep completes; remaining aggressor quantity is cancelled
  → InstrumentProcessor: check circuitBreakerPendingTransition == true
    → cbMonitor.isCapReached(count)?
      → true: handleStateTransition(HALTED, NONE)
      → false: handleStateTransition(INTRADAY_AUCTION, COLLECTION)
    → circuitBreakerPendingTransition = false
```

### Scenario: INTRADAY_AUCTION Collection and Uncrossing

```
StateTransition(target=INTRADAY_AUCTION, subPhase=COLLECTION)
  → InstrumentStateStore.transition(INTRADAY_AUCTION, COLLECTION)
  → stateStore.incrementIntradayAuctionCount()
  → collectionTimerDeadlineNanos = nanoTime() + collectionSeconds * 1e9
  → emitPhaseChange(id, INTRADAY_AUCTION, 0)

[during collection: limit orders accepted; market/IOC/FOK/stop rejected by state guard]

StateTransition(target=INTRADAY_AUCTION, subPhase=UNCROSSING) [from TradingScheduler timer]
  → InstrumentStateStore.transition(INTRADAY_AUCTION, UNCROSSING)
  → AuctionManager.runAuction(INTRADAY, bids, asks, engine, refPrice, events)
  → cbMonitor.onAuctionCompleted(nanoTime())   [reset cooldown]
  → InstrumentStateStore.transition(CONTINUOUS, NONE)
  → emitPhaseChange(id, CONTINUOUS, 0)
  → emitBookChanged()
```

### Scenario: POST_CLOSE TRADE_AT_LAST

```
Limit order at closing price arrives (state=POST_CLOSE)
  → InstrumentProcessor: state is POST_CLOSE
  → PostCloseManager.validateOrder(command, id, TRADE_AT_LAST, events)
    → closingPriceStore.getClosingPrice(id) → 160000000L (e.g. $16000.00)
    → command.price() == 160000000L → valid
    → return true
  → OrderManager.process(command, engine, stopList)
    → ClobMatchingEngine.submit() [matches against resting orders at close price]
```

```
Limit order at non-closing price arrives (state=POST_CLOSE, mode=TRADE_AT_LAST)
  → PostCloseManager.validateOrder(command, id, TRADE_AT_LAST, events)
    → command.price() != closingPrice
    → produce ExecType=REJECTED, OrdRejReason=2, Text="POST_CLOSE: only closing price accepted"
    → return false
  → InstrumentProcessor routes rejection event to session SPSC queue
```

---

## Configuration

### New configuration keys added to `MarketProperties`

| Config Key | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.schedule.pre-open-time` | `String` (HH:mm) | `"09:00"` | Time PRE_OPEN begins |
| `market.schedule.open-time` | `String` (HH:mm) | `"09:30"` | Time OPENING_AUCTION or CONTINUOUS begins |
| `market.schedule.auction-open` | `boolean` | `false` | Whether to run an opening auction |
| `market.schedule.intraday-auction-times` | `List<String>` | empty | Scheduled intraday auction times (HH:mm) |
| `market.schedule.pre-close-time` | `String` (HH:mm) | `"15:50"` | Time PRE_CLOSE begins |
| `market.schedule.close-time` | `String` (HH:mm) | `"16:00"` | Time CLOSING_AUCTION begins |
| `market.schedule.post-close-mode` | `PostCloseMode` | `TRADE_AT_LAST` | POST_CLOSE behaviour |
| `market.schedule.post-close-seconds` | `int` ≥ 0 | `600` | POST_CLOSE window duration in seconds |
| `market.auction.strategy` | `AuctionStrategyType` | `MAX_VOLUME` | Global auction uncrossing strategy |
| `market.auction.intraday-collection-seconds` | `int` ≥ 1 | `300` | Duration of intraday auction collection phase |
| `market.circuit-breaker.enabled` | `boolean` | `false` | Whether circuit breaker is active |
| `market.circuit-breaker.reference` | `CircuitBreakerReference` | `LAST_AUCTION` | Reference price source |
| `market.circuit-breaker.threshold-bps` | `int` ≥ 1 | required if enabled | Volatility band half-width in basis points |
| `market.circuit-breaker.cooldown-seconds` | `int` ≥ 0 | `60` | Cooldown after intraday auction |
| `market.instruments[*].auction-strategy` | `AuctionStrategyType` | global default | Per-instrument override |
| `market.instruments[*].max-intraday-auctions` | `int` ≥ 0 | `0` (unlimited) | Per-instrument daily cap |

### New valid config enum values (added to framework-patterns.md §8)

| Config key | Valid values |
|------------|-------------|
| `market.schedule.post-close-mode` | `TRADE_AT_LAST`, `NO_ENTRY` |
| `market.auction.strategy` | `MAX_VOLUME`, `MAX_VOLUME_MIDPOINT` |
| `market.instruments[*].auction-strategy` | `MAX_VOLUME`, `MAX_VOLUME_MIDPOINT` |
| `market.circuit-breaker.reference` | `LAST_AUCTION`, `LAST_TRADE` |

### JDBC schema additions

```sql
-- V4__add_market_phases.sql
-- Per-instrument phase config (stored in market_config_properties via key/value pattern)
-- No new tables needed; instrument-level overrides stored as instrument-id-scoped keys:
-- e.g. 'market.instruments.1.auction-strategy' = 'MAX_VOLUME_MIDPOINT'
-- e.g. 'market.instruments.1.max-intraday-auctions' = '3'
```

---

## Error Handling

| Condition | Behavior | Response |
|-----------|----------|----------|
| Order arrives during OPENING_AUCTION or CLOSING_AUCTION uncrossing | `InstrumentProcessor` state guard: book is frozen | `ExecType=REJECTED`, `OrdRejReason=2`, `Text="Instrument in auction uncrossing"` |
| Market/IOC/FOK/stop order arrives during PRE_OPEN, PRE_CLOSE, or INTRADAY_AUCTION collection | `PreTradeValidator` phase enforcement (primary); `InstrumentProcessor` state guard (secondary) | `OrdRejReason=2`, `Text="Order type not permitted in current market phase"` |
| Circuit breaker triggers but daily cap reached | `cbMonitor.isCapReached()` returns true | Instrument transitions to HALTED instead of INTRADAY_AUCTION; `emitPhaseChange(id, HALTED, 0)` |
| Auction finds no crossing orders (AU-5) | `AuctionResult.hasCrossing=false`; `runAuction()` returns 0 | No fills, no auction price published, no `LastTradePriceCache` update; instrument proceeds to next state normally |
| POST_CLOSE order at non-closing price | `PostCloseManager.validateOrder()` returns false | `ExecType=REJECTED`, `OrdRejReason=2`, `Text="POST_CLOSE: only closing price accepted"` |
| `StateTransition` command for illegal transition (e.g. SUSPENDED → CONTINUOUS directly) | `InstrumentStateStore.transition()` logs WARN and no-ops; instrument remains in current state | No event emitted; operator must correct via Operator Admin API |
| `AuctionStrategy` uncross throws unexpected exception | `AuctionManager.runAuction()` catches, logs FATAL, transitions instrument to HALTED | Prevents corrupt book state; operator intervention required |
| Invalid state transition during uncrossing (e.g. halt command arrives while uncrossing) | `InstrumentProcessor` defers: transition command is re-queued (via `PendingStateTransition` slot) for processing after uncross completes | Uncrossing completes atomically; deferred transition applied immediately after |

**Deferred transition mechanism**: `InstrumentProcessor` holds a single `TradingState pendingStateTransition` field (null if none). When a `StateTransition` command arrives while `stateStore.getState().bookFrozen()` returns true, the target state is stored in `pendingStateTransition` rather than applied immediately. After the uncross completes and the book unfreezes, `InstrumentProcessor` checks `pendingStateTransition` and applies it before processing further commands.

---

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) / Notes |
|-------|----------------------|--------------------|
| AC-MP-01 | `PreTradeValidator`, `InstrumentStateStore` | Phase enforcement table: PRE_OPEN row — LIMIT accepted, matching not invoked |
| AC-MP-02 | `PreTradeValidator` | Phase enforcement table: PRE_OPEN row — MARKET rejected, `OrdRejReason=2` |
| AC-MP-03 | `PreTradeValidator` | Phase enforcement table: PRE_OPEN row — IOC, FOK, STOP rejected |
| AC-MP-04 | `InstrumentStateStore`, `InstrumentProcessor` | Cancel and cancel/replace permitted; state guard only blocks matching |
| AC-MP-05 | `TradingScheduler`, `AuctionManager`, `InstrumentStateStore` | Schedule at `open-time`; `runAuction(OPENING)` → `transition(CONTINUOUS)` |
| AC-MP-06 | `TradingScheduler`, `InstrumentStateStore` | `auction-open=false`: `StateTransition(CONTINUOUS)` at `open-time` |
| AC-MP-07 | `InstrumentProcessor` state guard, `InstrumentStateStore.bookFrozen()` | Book frozen during uncrossing; all commands rejected |
| AC-MP-08 | `AuctionManager.runAuction`, `MaxVolumeAuctionStrategy.uncross` | Selects price maximizing executable volume; covered by `AuctionManagerOpeningAuctionTest` |
| AC-MP-09 | `MaxVolumeAuctionStrategy.bestVolumePrice` (tie-break helper) | Reference-price proximity → higher-price tie-break; covered by `AuctionManagerOpeningAuctionTest.should_useReferencePriceTieBreak_when_volumeIsEqual` |
| AC-MP-10 | `AuctionManager.runAuction`, `InstrumentProcessor.applyAuctionFills` | Single auction price; one synthetic fill event per matched pair |
| AC-MP-11 | `ClobMatchingEngine` | Unmatched orders remain after uncross (not inserted, not cancelled) |
| AC-MP-12 | `AuctionManager.runAuction()`, `ClobMatchingEngine.setLastTradePx()`, `PhaseChange` event | Auction price → `LastTradePriceCache` via `PhaseChange` event path |
| AC-MP-13 | `InstrumentProcessor.handleStateTransition()`, `StopList.checkTriggers()` | Triggered after uncross; stops enter book in CONTINUOUS |
| AC-MP-14 | `MaxVolumeAuctionStrategy`, `AuctionManager` | `hasCrossing=false` → no fills; instrument transitions to CONTINUOUS |
| AC-MP-15 | `CircuitBreakerMonitor`, `InstrumentProcessor` | CB trigger: `checkFill()` returns true; `handleStateTransition(INTRADAY_AUCTION, COLLECTION)` |
| AC-MP-16 | `TradingScheduler` | Scheduled `StateTransition` at `intraday-auction-times` entry |
| AC-MP-17 | Operator Admin API (Feature 021) → `TradingScheduler.triggerTransition()` | Operator command path |
| AC-MP-18 | `PreTradeValidator` | INTRADAY_AUCTION(COLLECTION) row in phase enforcement table |
| AC-MP-19 | `InstrumentStateStore`, `InstrumentProcessor` | Cancel, cancel/replace allowed in COLLECTION sub-phase |
| AC-MP-20 | `TradingScheduler` collection timer, `InstrumentProcessor` deadline guard | Timer fires `StateTransition(INTRADAY_AUCTION, UNCROSSING)` |
| AC-MP-21 | `CircuitBreakerMonitor.isCapReached()`, `InstrumentProcessor` | Cap reached: `handleStateTransition(HALTED)` instead |
| AC-MP-22 | `InstrumentProcessor.handleStateTransition()` | Operator-triggered path bypasses cap check (separate code path) |
| AC-MP-23 | `PreTradeValidator` | PRE_CLOSE row in phase enforcement table |
| AC-MP-24 | `TradingScheduler` | `StateTransition(CLOSING_AUCTION)` at `close-time` |
| AC-MP-25 | `AuctionManager.runAuction(..., isClosingAuction=true)`, `ClosingPriceStore.set` | Single fill price; closing-price store side-effect covered by `AuctionManagerClosingAuctionTest` |
| AC-MP-26 | `PhaseChange` event → `BookChangeConsumer` → `DepthCacheEntry.closePx` → `SessionStatsWriter` | `MDEntryType=5` published with close price |
| AC-MP-27 | `PostCloseManager.validateOrder` (TRADE_AT_LAST branch) | Closing price order accepted; delegates to `OrderManager` (existing `PostCloseManagerTest`) |
| AC-MP-28 | `PostCloseManager.validateOrder` | Non-closing price rejected; `OrdRejReason=2` (existing `PostCloseManagerTest`) |
| AC-MP-29 | `PreTradeValidator` | POST_CLOSE row in phase enforcement table |
| AC-MP-30 | `TradingScheduler` POST_CLOSE timer → `StateTransition(CLOSED)` → `InstrumentProcessor.cancelAllRestingOrders()` | All resting orders cancelled at window expiry |
| AC-MP-31 | `PreTradeValidator`, `PostCloseManager` | POST_CLOSE NO_ENTRY row — all new orders rejected |
| AC-MP-32 | `InstrumentProcessor` state guard | Cancel accepted in POST_CLOSE (all modes) |
| AC-MP-33 | `InstrumentStateStore`, `TradingScheduler.triggerTransition()` | HALTED → CONTINUOUS via operator |
| AC-MP-34 | `InstrumentStateStore`, `AuctionManager` | HALTED → INTRADAY_AUCTION(COLLECTION); pre-halt orders in book participate |
| AC-MP-35 | `InstrumentStateStore` transition rules | SUSPENDED → HALTED → CONTINUOUS path |
| AC-MP-36 | `InstrumentProcessor`: sweep completes, remainder cancelled, then `handleStateTransition()` | CB triggers after full `submit()` returns |
| AC-MP-37 | `CircuitBreakerMonitor.checkFill()` | Cooldown check: `nanoTime() - lastAuctionEndNanos < cooldownNanos` |
| AC-MP-38 | `MaxVolumeMidpointAuctionStrategy.uncross()` | Midpoint tie-breaking |
| AC-MP-39 | `TradingScheduler` + `InstrumentStateStore` + all components | End-to-end lifecycle integration test |
| AC-MP-40 | `TopologyAConfiguration` per-instrument `AuctionStrategy` selection | Per-instrument strategy bean wired from `InstrumentConfig.auctionStrategy` |
| AC-MP-41 | `InstrumentProcessor` state guard (`bookFrozen()`) | OPENING/CLOSING uncrossing: cancel/replace rejected |
| AC-MP-42 | `InstrumentProcessor` state guard + `PostCloseManager` | POST_CLOSE TRADE_AT_LAST: cancel/replace rejected |
| AC-MP-43 | `SessionTradingStateCache.setState` (per-instrument), `PreTradeValidator` step 3 | Per-instrument isolation: setState on one instrumentId only rejects orders for that instrumentId; verified end-to-end over FIX |
| AC-MP-44 | `SessionTradingStateCache.getState`, `PreTradeValidator` step 3 | CLOSED returned for the instrument → step 3 returns "Instrument not available for trading: CLOSED" |
| AC-MP-45 | `InstrumentProcessor.processCommand` STATE_TRANSITION branch, `InstrumentProcessor.emitRejectedEvent` (NEW guarded by `stateStore.isBookFrozen()`), `OrderManager.processCancel` (CANCEL not guarded) | NEW order rejected via emitRejectedEvent in HALTED; CANCEL bypasses the guard and reaches `OrderManager.processCancel` |
| AC-MP-46 | `InstrumentProcessor.handleStateTransition` (defer condition narrowed to auction UNCROSSING sub-phase) | Defer-on-frozen now keyed on `isAuctionState() && subPhase == UNCROSSING`, not `isBookFrozen()`, so HALTED → CONTINUOUS no longer queues into `pendingStateTransition` |

---

## Concurrency Notes

All new auction and circuit-breaker logic runs exclusively on the `matching-{N}` thread (T5) that owns the instrument. No new threads are introduced for auction execution.

**`TradingScheduler` → `InstrumentProcessor` handoff**: the Spring cron thread submits `StateTransition` commands to the `MpscArrayQueue` (the existing inbound MPSC command queue). The matching thread processes them in FIFO order, interleaved with normal order commands. This is safe: the MPSC queue is the established boundary between all command producers and the matching thread.

**`SharedMarketStateStore` visibility**: `InstrumentProcessor` writes `TradingState` to the shared store using `VarHandle.setRelease()` after each transition completes. `PreTradeValidator` on the session thread reads via `VarHandle.getAcquire()`. The slight staleness is acceptable: a session thread may see the previous state for a brief window after a transition. The matching-layer secondary guard catches any commands that slip through during this window. This is the same pattern already used for `MarketStateManager` (`AtomicBoolean` for open/closed).

**Circuit breaker transition atomicity**: the CB flag (`circuitBreakerPendingTransition`) is set and checked within the same `InstrumentProcessor.processCommand()` call on the matching thread. No cross-thread visibility is needed.

**`ClosingPriceStore` thread ownership**: each instrument's `closingPrices[]` slot is written only by the matching thread that owns that instrument (via `instrumentId % poolSize`). `PostCloseManager` runs on the same matching thread. No cross-thread access occurs.

**Thread ownership table additions** (supplements `concurrency.md` §3):

| Mutable State | Owner Thread | Sharing |
|--------------|-------------|---------|
| `InstrumentStateStore` (per instrument) | `matching-{N}` (T5) | None |
| `AuctionManager` state | `matching-{N}` (T5) | None |
| `CircuitBreakerMonitor` state (per instrument) | `matching-{N}` (T5) | None |
| `ClosingPriceStore.closingPrices[]` slot | `matching-{N}` (T5) | None per slot |
| `SharedMarketStateStore.states[]` slot | `matching-{N}` (T5) writes; `session-oe-{N}` (T1) reads | `VarHandle` release/acquire |
| `collectionTimerDeadlineNanos` | `matching-{N}` (T5) | None |
| `pendingStateTransition` | `matching-{N}` (T5) | None |

**PhaseChange SPSC queue**: a small `SpscArrayQueue<DirectBuffer>` (capacity 16, drop-on-full) per instrument partition. The matching thread writes `PhaseChange` events; the market data consumer thread (T6) reads them. Same ownership protocol as `BookChanged` buffer pool (§10.5 in concurrency.md). Dropped `PhaseChange` events mean the market data layer misses a trading status update; this is acceptable (the next `BookChanged` will still carry the correct state on reconnect/re-subscribe). Overflow increments `queue.phasechange.overflow` Agrona counter.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 001 — CLOB Matching Engine | `AuctionManager` uses `ClobMatchingEngine.submit()` for fill generation during uncrossing; `InstrumentProcessor.processCommand()` extension builds on existing dispatch structure; `StopList.checkTriggers()` called with auction price after uncross |
| Feature 004 — Pre-Trade Checks | `PreTradeValidator` extended to enforce 10-state order-type compatibility table; `MarketStateStore` interface introduced as a clean dependency boundary between session and matching layers |
| Feature 006 — Market Data | `PhaseChange` event (eventType=4) delivers `TradingState` and closing price to `BookChangeConsumer`; `DepthCacheEntry.tradingStatus` and `closePx` updated; `TradingStatusWriter` and `SessionStatsWriter` already designed in market-marketdata.md; closing price published as `MDEntryType=5` via `SessionStatsWriter` |
| Feature 007 — Stop Order Trigger | `StopList.checkTriggers(auctionPrice, auctionPrice)` called after each auction uncross; triggered stops enter the book at the start of CONTINUOUS state; auction price updates `ClobMatchingEngine.lastTradePx()` (and thus the CLOB slot of `LastTradePriceCache` via `PriceReference` event) |
| Feature 008 — Cancel-on-Disconnect | CoD fires in all phases; `CancelAll` commands are always accepted. During OPENING_AUCTION/CLOSING_AUCTION uncrossing, the `CancelAll` command arrives but `processCommand()` defers it as a `pendingStateTransition`-style mechanism — specifically, it is added to a small per-instrument `pendingCancelAll` queue (capacity 4) processed after the uncross. The `cancelAll()` path in `OrderManager` is unchanged |
| Feature 021 — Operator Admin API | `TradingScheduler.triggerTransition()` is the integration point for operator-issued phase transitions; Feature 021 will call this method to deliver HALT, RESUME, SUSPEND, RESUME_FROM_SUSPEND commands |

---

## Change Log

| Date | Section | Change | Reason |
|------|---------|--------|--------|
| 2026-03-18 | §SBE Wire Format Changes — `commandType=5` | Added note confirming `commandType=5` is the canonical value for `StateTransition` and that values 6/7/8 are reserved for KillSwitch variants (Feature 020) with no collision | CM-14: explicit confirmation that there is no conflict with KillSwitch command types |
| 2026-03-18 | §Modified Classes — `TradingScheduler` | Replaced the single sentence "submits StateTransition commands via the existing SessionDispatcher → MpscArrayQueue path" with an expanded paragraph explicitly stating that `StateTransition` is NOT bypassed through the sequencer; it flows through the sequencer (EmbeddedSequencer in Topology A, SequencerProcessor + Chronicle Queue in Topology B/C) like any other `MatchingCommand` | CF-07: clarify that the sequencer is not bypassed, ensuring all replicas see state transitions in sequence order for deterministic replay |
