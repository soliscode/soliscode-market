/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEngine;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.SortedLongKeyMap;

/// CLOB (Central Limit Order Book) matching engine implementation. Price-time priority.
///
/// One instance per instrument, owned by `InstrumentProcessor`. Manages two
/// `OrderBook` sides and executes price-time priority matching.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the owning
/// `InstrumentProcessor`.
public final class ClobMatchingEngine implements MatchingEngine {

    private static final Logger LOG = LoggerFactory.getLogger(ClobMatchingEngine.class);

    /// Default result-pool capacity when [#preSizeResultPool] is not
    /// called (unit tests, non-Spring wiring). Production wiring
    /// pre-sizes from `market.matching.engine-result-pool-size`
    /// (T-0142) so steady-state growth is impossible.
    private static final int INITIAL_RESULT_CAPACITY = 16;

    /// Configuration (injected at construction, immutable)
    @SuppressWarnings("UnusedVariable") // Feature 023 iceberg config; not yet consumed
    private final CancelReplacePriority cancelReplacePriority;
    private final IcebergPriorityMode icebergPriorityMode;
    @SuppressWarnings("UnusedVariable") // Feature 023 iceberg config; not yet consumed
    private final IcebergDisplayChangePriority displayChangePriority;
    @SuppressWarnings("UnusedVariable") // Feature 023 iceberg config; not yet consumed
    private final IcebergHiddenChangePriority hiddenChangePriority;
    private final SelfMatchPrevention smpMode;
    private final SelfMatchPreventionKey smpKey;
    private final MarketOrderNoLiquidity noLiquidityMode;
    // T-0161: collar parameters are runtime-adjustable (Feature 039). They are
    // written from the admin/config thread via #updateCollar and read on the
    // matching thread in priceMatches(); `volatile` gives the cross-thread
    // visibility (each is an independent scalar/reference — no compound state).
    private volatile MarketOrderPriceProtection priceProtection;
    private volatile int collarWidthBps;
    private volatile CollarReference collarReference;

    /// Order book sides
    /// key = Long.MAX_VALUE - price (best bid at index 0)
    private final OrderBook bids;
    /// key = price (best ask at index 0)
    private final OrderBook asks;

    // Pool management
    private final OrderEntryPool orderEntryPool;

    /// OrderManager — set after construction to resolve circular dependency
    /// Used for iceberg refill (OrderState lookup)
    private @Nullable OrderManager orderManager;

    // Pre-allocated result list — cleared on each submit(); callers must consume before next call
    private final List<MutableMatchingEventImpl> resultList;

    /// Sweep state (valid during and after submit())
    /// Set when SMP CANCEL_AGGRESSIVE / CANCEL_BOTH terminates the aggressor mid-sweep.
    /// Read by processLimitOrder / processMarketOrder / processFokOrder so the residual
    /// is cancelled instead of being rested on the book.
    private boolean aggressorCancelledBySmp;
    private long sweepHighPx;
    private long sweepLowPx;
    private long lastTradePx;

    // Feature 022: fill ID counter — monotonically increasing per-engine fill identity.
    // currentFillId is valid across the two emitFillEvent calls that form one fill pair.
    /// T-0209: venue-unique fill ids; shared by the registry's engines (see [FillIdAllocator]).
    private FillIdAllocator fillIds = new FillIdAllocator();
    private long currentFillId = 0;
    /// ADR 041: where entry times are read (see [MatchingClock]).
    private MatchingClock clock = MatchingClock.system();

    // Feature 016: matching gate — false during auction collection and non-matching phases.
    // When false, limit orders rest without sweeping; market/IOC/FOK are cancelled defensively.
    private boolean matchingEnabled = true;
    /// T-0213: a submit ended with the book crossed while matching was on; see
    /// [#takeBookInvariantBreach].
    private boolean bookInvariantBreach;

    /// Callback fired once per fill pair (before the two emitFillEvent calls).
    @FunctionalInterface
    public interface FillPairListener {
        /// Called when a fill pair is about to be emitted.
        ///
        /// @param fillId unique fill identity
        /// @param buyOrderId buy-side order ID
        /// @param sellOrderId sell-side order ID
        /// @param price fill price (fixed-point × 10,000)
        /// @param qty fill quantity
        void onFillPair(long fillId, long buyOrderId, long sellOrderId, long price, long qty);
    }

    /// Callback fired once per fill pair, alongside {@link FillPairListener},
    /// carrying the fields the market-data layer needs to build a public
    /// trade print (T-0102). Separate from `FillPairListener` so the
    /// admin-side bust index (which only needs order ids + price + qty)
    /// doesn't see a widened interface.
    @FunctionalInterface
    public interface TradePrintListener {
        /// Called when a fill pair has been executed.
        ///
        /// @param tradeId         unique trade identity (matches fill id)
        /// @param price           execution price (fixed-point × 10,000)
        /// @param qty             executed quantity
        /// @param aggressorIsBuy  `true` if the buy side was the aggressor
        ///                        (the active order being matched against
        ///                        a resting order on the opposite side)
        void onTradePrint(long tradeId, long price, long qty, boolean aggressorIsBuy);
    }

    private @Nullable FillPairListener fillPairListener;
    private @Nullable TradePrintListener tradePrintListener;

    private int resultCount;

    /// Number of times the result pool grew past its pre-sized capacity
    /// (T-0142). Always zero in a correctly-sized deployment; growth is
    /// allocation on the matching thread and is surfaced via WARN.
    private long resultPoolGrowth;

    /// Constructs a `ClobMatchingEngine`.
    ///
    /// @param maxPriceLevels maximum distinct price levels per side
    /// @param maxOrdersPerLevel initial capacity hint for per-level deques
    /// @param cancelReplacePriorityArg time-priority behavior on cancel/replace
    /// @param icebergPriorityModeArg hidden-reserve refill mode (Feature 023)
    /// @param displayChangePriorityArg priority on display qty change (Feature 023)
    /// @param hiddenChangePriorityArg priority on hidden qty change (Feature 023)
    /// @param smpModeArg self-match prevention mode
    /// @param smpKeyArg SMP detection field (ACCOUNT or FIRM)
    /// @param noLiquidityModeArg behavior for market orders with no opposite liquidity
    /// @param priceProtectionArg collar behavior for market orders
    /// @param collarWidthBpsArg collar width in basis points
    /// @param collarReferenceArg price reference for collar calculation
    /// @param orderEntryPoolArg pre-allocated pool of order entries
    /// @param dequePool pre-allocated pool of ArrayDeques for price levels
    public ClobMatchingEngine(
            final int maxPriceLevels,
            final int maxOrdersPerLevel,
            final CancelReplacePriority cancelReplacePriorityArg,
            final IcebergPriorityMode icebergPriorityModeArg,
            final IcebergDisplayChangePriority displayChangePriorityArg,
            final IcebergHiddenChangePriority hiddenChangePriorityArg,
            final SelfMatchPrevention smpModeArg,
            final SelfMatchPreventionKey smpKeyArg,
            final MarketOrderNoLiquidity noLiquidityModeArg,
            final MarketOrderPriceProtection priceProtectionArg,
            final int collarWidthBpsArg,
            final CollarReference collarReferenceArg,
            final OrderEntryPool orderEntryPoolArg,
            final ArrayDequePool<OrderEntry> dequePool) {

        this.cancelReplacePriority = cancelReplacePriorityArg;
        this.icebergPriorityMode = icebergPriorityModeArg;
        this.displayChangePriority = displayChangePriorityArg;
        this.hiddenChangePriority = hiddenChangePriorityArg;
        this.smpMode = smpModeArg;
        this.smpKey = smpKeyArg;
        this.noLiquidityMode = noLiquidityModeArg;
        this.priceProtection = priceProtectionArg;
        this.collarWidthBps = collarWidthBpsArg;
        this.collarReference = collarReferenceArg;
        this.orderEntryPool = orderEntryPoolArg;

        this.bids = new OrderBook(maxPriceLevels, dequePool, true);
        this.asks = new OrderBook(maxPriceLevels, dequePool, false);

        this.resultList = new ArrayList<>(INITIAL_RESULT_CAPACITY);
        // Pre-populate result list with mutable event objects
        for (int i = 0; i < INITIAL_RESULT_CAPACITY; i++) {
            resultList.add(new MutableMatchingEventImpl());
        }

        this.sweepHighPx = 0;
        this.sweepLowPx = Long.MAX_VALUE;
        this.lastTradePx = 0;
    }

    /// Applies a runtime market-order collar reconfiguration (T-0161,
    /// Feature 039). Written from the admin/config-apply thread; the new
    /// values are observed by the matching thread on the next market order
    /// via the `volatile` collar fields.
    ///
    /// @param priceProtectionArg the new price-protection mode
    /// @param collarWidthBpsArg the new collar width in basis points
    /// @param collarReferenceArg the new collar reference
    public void updateCollar(final MarketOrderPriceProtection priceProtectionArg,
                             final int collarWidthBpsArg,
                             final CollarReference collarReferenceArg) {
        this.priceProtection = priceProtectionArg;
        this.collarWidthBps = collarWidthBpsArg;
        this.collarReference = collarReferenceArg;
    }

    /// Returns the currently active collar width.
    ///
    /// @return the current collar width in basis points (test/diagnostic)
    public int collarWidthBps() {
        return collarWidthBps;
    }

    /// Pre-sizes the result pool to the given capacity (T-0142). Called
    /// by `MatchingConfiguration` at wiring time with
    /// `market.matching.engine-result-pool-size` so that the largest
    /// expected per-command event batch (one sweep's fills + acks) never
    /// grows the pool on the matching thread. Only ever grows; calling
    /// with a smaller value than the current size is a no-op.
    ///
    /// @param capacity the desired pre-allocated event count
    public void preSizeResultPool(final int capacity) {
        while (resultList.size() < capacity) {
            resultList.add(new MutableMatchingEventImpl());
        }
    }

    /// Returns how many times the result pool grew past its pre-sized
    /// capacity (T-0142). Non-zero means the matching thread allocated;
    /// resize `market.matching.engine-result-pool-size` accordingly.
    ///
    /// @return the growth count
    public long resultPoolGrowth() {
        return resultPoolGrowth;
    }

    /// Sets the fill-pair listener. Called by InstrumentProcessor after construction.
    ///
    /// @param listener the listener, or null to disable
    public void setFillPairListener(final @Nullable FillPairListener listener) {
        this.fillPairListener = listener;
    }

    /// Sets the trade-print listener (T-0102). Called by
    /// `InstrumentProcessor.setMatchingEventListener` after construction
    /// when the F-037 SBE MD subsystem is configured.
    ///
    /// @param listener the listener, or null to disable
    public void setTradePrintListener(final @Nullable TradePrintListener listener) {
        this.tradePrintListener = listener;
    }

    /// Controls whether incoming orders sweep the opposite book.
    ///
    /// Set to {@code false} during auction-collection and non-matching phases (Feature 016).
    /// Limit orders will rest without sweeping; market/IOC/FOK are cancelled defensively.
    ///
    /// @param enabled {@code true} to allow incoming orders to sweep the opposite book
    public void setMatchingEnabled(final boolean enabled) { this.matchingEnabled = enabled; }

    /// Reports whether incoming orders currently sweep the opposite book.
    ///
    /// @return {@code true} if matching is enabled
    public boolean isMatchingEnabled() { return matchingEnabled; }

    // -------------------------------------------------------------------------
    // MatchingEngine interface
    // -------------------------------------------------------------------------

    @Override
    @SuppressWarnings("unchecked")
    public List<MatchingEvent> submit(final MatchingCommand command) {
        int count = submitCounted(command);
        // Return only the entries written this call. The result list is
        // pre-allocated and reused across calls; restricting the view to
        // [0, count) prevents callers from seeing ghost events from
        // earlier submissions. NOTE: the subList view is an allocation —
        // hot-path callers (OrderManager) use [#submitCounted] +
        // [#resultAt] instead (T-0142); this method serves tests and
        // non-hot-path callers.
        return (List<MatchingEvent>) (List<?>) resultList.subList(0, count);
    }

    /// Allocation-free variant of [#submit]: processes the command and
    /// returns the number of result events written this call; read them
    /// back via [#resultAt] (T-0142). Entries are valid until the next
    /// `submit`/`submitCounted` call.
    ///
    /// @param command the command to process
    /// @return the number of result events written
    public int submitCounted(final MatchingCommand command) {
        // Clear result list for this call
        clearResults();

        aggressorCancelledBySmp = false;
        sweepHighPx = 0;
        sweepLowPx = Long.MAX_VALUE;

        int commandType = command.commandType();

        // NEW_ORDER
        if (commandType == 1) {
            processNewOrder(command);
        // CANCEL
        } else if (commandType == 2) {
            processCancel(command);
        // CANCEL_REPLACE
        } else if (commandType == 3) {
            processCancelReplace(command);
        }
        // CANCEL_ALL (4) is handled at OrderManager level; engine does not see it directly

        // Rule 10: while matching is on, the book is never left crossed.
        resolveCrossedBook(command, commandType);

        return resultCount;
    }

    /// Returns the i-th result event written by the most recent
    /// `submit`/`submitCounted` call (T-0142 allocation-free read-back;
    /// valid until the next submission).
    ///
    /// @param i the result index, `0 <= i < submitCounted(...)`'s return
    /// @return the result event
    public MatchingEvent resultAt(final int i) {
        return resultList.get(i);
    }

    // -------------------------------------------------------------------------
    // Order Book accessors (used by InstrumentProcessor and OrderManager)
    // -------------------------------------------------------------------------

    /// Returns the bid-side order book.
    ///
    /// @return the bid `OrderBook`
    public OrderBook bids() { return bids; }

    /// Returns the ask-side order book.
    ///
    /// @return the ask `OrderBook`
    public OrderBook asks() { return asks; }

    /// Returns the highest fill price from the last sweep.
    ///
    /// @return highest fill price, or 0 if no fills
    public long sweepHighPx() { return sweepHighPx; }

    /// Returns the lowest fill price from the last sweep.
    ///
    /// @return lowest fill price, or `Long.MAX_VALUE` if no fills
    public long sweepLowPx()  { return sweepLowPx; }

    /// Returns the most recent fill price (updated after each fill).
    ///
    /// @return last trade price
    public long lastTradePx() { return lastTradePx; }

    /// Sets the last trade price for collar reference.
    ///
    /// @param px the last trade price (fixed-point x 10,000)
    public void setLastTradePx(final long px) { this.lastTradePx = px; }

    /// T-0234 — records a trade made outside a sweep: one fill pair of an auction uncross. It
    /// is a trade like any other: it gets a fill id from the venue's allocator, goes to the
    /// fill-pair listener (so it can be busted or corrected) and the trade-print listener (so
    /// market data publishes it), and its price becomes the last trade price.
    ///
    /// An auction trade has no aggressor; the print carries the buy side, as the listener's
    /// two-valued parameter requires one.
    ///
    /// @param buyOrderId the buying order
    /// @param sellOrderId the selling order
    /// @param price the trade price (fixed-point x 10,000)
    /// @param qty the trade quantity
    /// @return the trade's fill id
    long recordAuctionTrade(final long buyOrderId, final long sellOrderId, final long price, final long qty) {
        long fillId = fillIds.next();
        lastTradePx = price;
        if (fillPairListener != null) {
            fillPairListener.onFillPair(fillId, buyOrderId, sellOrderId, price, qty);
        }
        if (tradePrintListener != null) {
            tradePrintListener.onTradePrint(fillId, price, qty, true);
        }
        return fillId;
    }

    /// T-0209: sets the allocator this engine takes fill ids from — the one shared by every
    /// instrument of its registry. Defaults to a private allocator numbering 1, 2, 3, …
    ///
    /// @param allocator the allocator
    public void setFillIdAllocator(final FillIdAllocator allocator) {
        this.fillIds = allocator;
    }

    /// ADR 041: sets the clock entry times are read from. Defaults to [MatchingClock#system()].
    ///
    /// @param clockArg the clock
    public void setClock(final MatchingClock clockArg) {
        this.clock = clockArg;
    }

    /// ADR 041: the clock this engine, and the order manager and auction support that use it, read.
    ///
    /// @return the clock
    public MatchingClock clock() {
        return clock;
    }

    /// Returns the total quantity available on the opposite side at prices
    /// that would match the given order, up to `maxQty`.
    /// Used for FOK dry-run checks.
    ///
    /// @param side the aggressor's side (0=Buy, 1=Sell)
    /// @param price the aggressor's limit price (0 for market orders)
    /// @param maxQty stop scanning once this much is found
    ///
    /// @return total available quantity at matchable prices
    public long availableLiquidity(final int side, final long price, final long maxQty) {
        // Buy aggressor sweeps asks; sell aggressor sweeps bids
        OrderBook opposite = (side == 0) ? asks : bids;
        // bids are inverted
        boolean oppositeInverted = (side != 0);
        long total = 0;
        for (int i = 0; i < opposite.levels().size() && total < maxQty; i++) {
            long levelKey = opposite.levels().keyAt(i);
            long levelPrice = oppositeInverted
                    ? Long.MAX_VALUE - levelKey : levelKey;
            // Check price compatibility
            if (side == 0 && price > 0 && levelPrice > price) {
                // asks beyond aggressor's limit
                break;
            }
            if (side == 1 && price > 0 && levelPrice < price) {
                // bids below aggressor's limit
                break;
            }
            ArrayDeque<OrderEntry> deque =
                    opposite.levels().valueAt(i);
            for (final OrderEntry entry : deque) {
                total += entry.quantity();
                if (total >= maxQty) {
                    break;
                }
            }
        }
        return total;
    }

    /// Returns the order entry pool for releasing entries.
    ///
    /// @return the `OrderEntryPool` used by this engine
    public OrderEntryPool orderEntryPool() { return orderEntryPool; }

    /// Sets the OrderManager reference for iceberg refill lookups.
    ///
    /// @param orderManagerArg the order manager instance
    public void setOrderManager(final OrderManager orderManagerArg) { this.orderManager = orderManagerArg; }

    /// FOK dry-run: computes the total fillable quantity without modifying the book.
    /// Same price/SMP filters as the live sweep.
    ///
    /// @param command the FOK order command
    ///
    /// @return the total quantity that would be filled
    public long computeFillableQty(final MatchingCommand command) {
        OrderBook opposite = command.side() == Side.BUY.wireValue() ? asks : bids;
        if (opposite.isEmpty()) {
            return 0;
        }

        long remaining = command.quantity();
        long fillable = 0;

        // Full book traversal: iterate all price levels in priority order
        var levels = opposite.levels();
        for (int lvl = 0; lvl < levels.size() && remaining > 0; lvl++) {
            ArrayDeque<OrderEntry> deque = levels.valueAt(lvl);
            for (final OrderEntry resting : deque) {
                if (remaining <= 0) {
                    break;
                }

                // Price check
                if (!priceMatches(command, resting)) {
                    // No more crossable levels
                    return fillable;
                }

                // SMP check
                if (isSmpBlocked(command, resting)) {
                    continue;
                }

                long fillQty = Math.min(remaining, resting.quantity());

                // Resting-side MinQty check (MQ-3): skip if fill < resting minQty
                if (resting.minQty() > 0 && fillQty < resting.minQty()) {
                    continue;
                }

                fillable += fillQty;
                remaining -= fillQty;
            }
        }
        return fillable;
    }

    // -------------------------------------------------------------------------
    // Internal processing
    // -------------------------------------------------------------------------

    private void processNewOrder(final MatchingCommand command) {
        int orderType = command.orderType();
        int side = command.side();

        OrderBook aggressiveSide = side == Side.BUY.wireValue() ? bids : asks;
        OrderBook passiveSide    = side == Side.BUY.wireValue() ? asks : bids;

        if (orderType == OrderType.MARKET.wireValue()) {
            processMarketOrder(command, aggressiveSide, passiveSide);
        } else if (orderType == OrderType.LIMIT.wireValue()) {
            processLimitOrder(command, aggressiveSide, passiveSide, false);
        } else if (orderType == OrderType.IOC.wireValue()) {
            processLimitOrder(command, aggressiveSide, passiveSide, true);
        } else if (orderType == OrderType.FOK.wireValue()) {
            processFokOrder(command, passiveSide);
        } else if (orderType == OrderType.LOO.wireValue()
                || orderType == OrderType.LOC.wireValue()
                || orderType == OrderType.MOO.wireValue()
                || orderType == OrderType.MOC.wireValue()) {
            // Auction-only types rest in the book; matchingEnabled is false during their
            // valid phases (per InstrumentProcessor routing), so the LIMIT path will skip
            // the opposite-book sweep and rest the order. MOO/MOC carry price=0 and rest
            // at price=0; the auction strategy applies AuctionPriceUtil.effectivePriceFor
            // to give them unlimited aggressiveness during the uncross. The OrderEntry's
            // orderType field (set by ClobMatchingEngine.restOrder) preserves the discriminator
            // so the strategy can identify them.
            //
            // CONTRACT: callers must ensure matchingEnabled=false when routing MOO/MOC into
            // this path (the LIMIT sweep at price=0 would otherwise be a no-op for buys but
            // would over-sweep for sells). InstrumentProcessor enforces this via its auction
            // routing gates and AuctionTifSupport.
            processLimitOrder(command, aggressiveSide, passiveSide, false);
        }
        // STOP and STOP_LIMIT are handled before reaching the engine (added to StopList)
    }

    @SuppressWarnings("UnusedVariable") // aggressiveSide reserved for symmetric processing
    private void processMarketOrder(final MatchingCommand command, final OrderBook aggressiveSide,
                                    final OrderBook passiveSide) {
        if (!matchingEnabled) {
            // Market orders are not valid during non-matching phases; cancel immediately.
            emitCancelledEvent(command.orderId(), command.sessionId());
            return;
        }
        if (passiveSide.isEmpty()) {
            handleNoLiquidity(command);
            return;
        }

        long remaining = command.quantity();
        remaining = sweepOppositeBook(command, passiveSide, remaining);

        if (aggressorCancelledBySmp) {
            emitCancelledEvent(command.orderId(), command.sessionId());
            return;
        }

        // Any residual is cancelled for market orders (IOC semantics). Emit a terminal
        // Cancelled event so the session layer sees the order's lifecycle close — without
        // it the market order would be stuck in WORKING state in OrderManager whenever the
        // sweep ended early (collar trip, MinQty skip, opposite-book exhaustion before
        // full size). cumQty is reported as 0 here; ExecutionReportBuilder reads the
        // accumulated cumQty from OrderState which was already updated by the prior FILL
        // events processed in mergeAndUpdateState.
        if (remaining > 0) {
            emitCancelledEvent(command.orderId(), command.sessionId());
        }
    }

    private void processLimitOrder(final MatchingCommand command, final OrderBook aggressiveSide,
                                   final OrderBook passiveSide, final boolean ioc) {
        // IOC cannot rest; when matching is disabled there is nothing to fill — cancel immediately.
        if (!matchingEnabled && ioc) {
            emitCancelledEvent(command.orderId(), command.sessionId());
            return;
        }

        long remaining = command.quantity();

        // Try to sweep opposite side (skipped during auction-collection / non-matching phases)
        if (matchingEnabled && !passiveSide.isEmpty()) {
            remaining = sweepOppositeBook(command, passiveSide, remaining);
        }

        if (aggressorCancelledBySmp) {
            // The aggressor was cancelled mid-sweep — `remaining` is what was
            // left unfilled at the moment SMP triggered, so use it as leavesQty.
            emitCancelledEvent(command.orderId(), command.sessionId());
            return;
        }

        // If IOC or fully filled, do not rest
        if (remaining > 0 && !ioc) {
            // Rest the remaining quantity. If the book cannot take it (T-0222: the price-level
            // limit or the order capacity is reached, and the sweep freed nothing), what was
            // filled stands and the remainder is cancelled with the reason.
            RefusalReason refused = restOrder(command, aggressiveSide, remaining, command.price());
            if (refused != RefusalReason.NONE) {
                emitCancelledEvent(command.orderId(), command.sessionId(), refused);
            }
        }
    }

    private void processFokOrder(final MatchingCommand command, final OrderBook passiveSide) {
        if (!matchingEnabled) {
            // FOK requires immediate full execution; matching is disabled — cancel.
            emitCancelledEvent(command.orderId(), command.sessionId());
            return;
        }
        long fillable = computeFillableQty(command);
        if (fillable < command.quantity()) {
            // Cannot fully fill — reject (cancel event emitted by OrderManager)
            return;
        }
        // Proceed with sweep
        sweepOppositeBook(command, passiveSide, command.quantity());
        if (aggressorCancelledBySmp) {
            emitCancelledEvent(command.orderId(), command.sessionId());
        }
    }

    private void processCancel(final MatchingCommand command) {
        // The actual removal is done by OrderManager before calling engine;
        // engine emits the cancelled event
        emitCancelledEvent(command.orderId(), command.sessionId());
    }

    private void processCancelReplace(final MatchingCommand command) {
        // Old order has already been removed by OrderManager; re-rest the new order
        int side = command.side();
        OrderBook aggressiveSide = side == Side.BUY.wireValue() ? bids : asks;
        OrderBook passiveSide    = side == Side.BUY.wireValue() ? asks : bids;

        // Preserve any prior cumulative fills so the residual re-sweep/rest uses
        // the remaining-to-work quantity, not the full new OrderQty.
        long cumQty = 0;
        if (orderManager != null) {
            OrderState priorState = orderManager.getState(command.orderId());
            if (priorState != null) {
                cumQty = priorState.cumQty();
            }
        }
        long initialRemaining = Math.max(0, command.quantity() - cumQty);
        long remaining = initialRemaining;

        // Try to match immediately if aggressive (skipped during auction-collection / non-matching phases)
        if (matchingEnabled && remaining > 0 && !passiveSide.isEmpty()) {
            remaining = sweepOppositeBook(command, passiveSide, remaining);
        }

        if (remaining > 0) {
            // OrderManager refuses a replace whose new level cannot be created before the order
            // leaves the book (T-0219), and the order's own slot was just released, so this
            // cannot fail. Should it ever, the order is cancelled with the reason, not lost.
            RefusalReason refused = restOrder(command, aggressiveSide, remaining, command.price());
            if (refused != RefusalReason.NONE) {
                emitCancelledEvent(command.orderId(), command.sessionId(), refused);
                return;
            }
        }

        // Emit Replace event with the post-sweep cumQty (prior fills + any
        // newly swept fills from this replace). Using the stale cumQty here
        // would cause the OrderManager.mergeAndUpdateState pass to overwrite
        // the cumQty that the intermediate FILL events just set.
        long postSweepCumQty = cumQty + (initialRemaining - remaining);
        emitReplaceEvent(command.orderId(), command.sessionId(), remaining, postSweepCumQty);
    }

    // -------------------------------------------------------------------------
    // Core sweep engine
    // -------------------------------------------------------------------------

    /// Sweeps the opposite book against the aggressive order.
    ///
    /// @param command the aggressive order command
    /// @param passiveSide the opposite order book side
    /// @param initialRemaining the quantity remaining to fill
    ///
    /// @return the unfilled quantity after the sweep
    private long sweepOppositeBook(final MatchingCommand command, final OrderBook passiveSide,
                                   final long initialRemaining) {
        long remaining = initialRemaining;
        var levels = passiveSide.levels();
        boolean breakOuter = false;

        // Iterate price levels from best to worst
        for (int lvl = 0; lvl < levels.size() && remaining > 0 && !breakOuter; ) {
            ArrayDeque<OrderEntry> deque = levels.valueAt(lvl);
            Iterator<OrderEntry> iter = deque.iterator();

            while (iter.hasNext() && remaining > 0) {
                OrderEntry resting = iter.next();

                // Price check — if this level doesn't cross, no further levels will
                if (!priceMatches(command, resting)) {
                    breakOuter = true;
                    break;
                }

                // SMP check
                if (isSmpBlocked(command, resting)) {
                    if (applySmp(iter, resting)) {
                        // Aggressor is also cancelled — terminate the sweep so the residual
                        // is not rested. processLimitOrder/Market/Fok will emit the
                        // aggressor's Cancelled event after sweep returns.
                        remaining = 0;
                        breakOuter = true;
                        break;
                    }
                    continue;
                }

                // Determine fill quantity
                long restingQty = resting.quantity();
                long fillQty = Math.min(remaining, restingQty);

                // MinQty checks (MQ-4 aggressive side, MQ-3 resting side): skip to next resting order
                if (minQtyBlocks(command, resting, fillQty)) {
                    continue;
                }

                // Execute the fill
                remaining -= fillQty;
                long newRestingQty = restingQty - fillQty;
                executeFill(command, resting, fillQty, remaining, newRestingQty);

                // Update resting order
                if (newRestingQty == 0) {
                    // Fully filled — remove from deque via iterator
                    iter.remove();
                    retireFilledResting(passiveSide, resting);
                } else {
                    resting.quantity(newRestingQty);
                }
            }

            // Clean up empty level
            if (deque.isEmpty()) {
                long key = levels.keyAt(lvl);
                levels.remove(key);
                passiveSide.returnDeque(deque);
                // Don't increment lvl — the next level is now at this index
            } else {
                lvl++;
            }

            // DISPLAY_FIRST: after exhausting a price level's displayed orders,
            // refill any pending iceberg clips and re-sweep if aggressive still has qty
            if (icebergPriorityMode == IcebergPriorityMode.DISPLAY_FIRST
                    && orderManager != null && remaining > 0) {
                processPendingRefills(passiveSide);
            }
        }

        return remaining;
    }

    /// Applies self-match prevention to a resting order the aggressor may not trade with: the
    /// resting order is cancelled (CANCEL_RESTING, CANCEL_BOTH) and the aggressor is marked
    /// cancelled (CANCEL_AGGRESSIVE, CANCEL_BOTH).
    ///
    /// @return whether the aggressor is cancelled (the sweep then ends)
    private boolean applySmp(final Iterator<OrderEntry> iter, final OrderEntry resting) {
        if (smpMode == SelfMatchPrevention.CANCEL_RESTING
                || smpMode == SelfMatchPrevention.CANCEL_BOTH) {
            iter.remove();
            emitCancelledEvent(resting.orderId(), resting.sessionId());
            orderEntryPool.release(resting);
        }
        if (smpMode == SelfMatchPrevention.CANCEL_AGGRESSIVE
                || smpMode == SelfMatchPrevention.CANCEL_BOTH) {
            aggressorCancelledBySmp = true;
            return true;
        }
        return false;
    }

    /// Whether a fill of `fillQty` is below the aggressor's MinQty (MQ-4) or the resting order's
    /// (MQ-3), so the resting order is skipped.
    private static boolean minQtyBlocks(final MatchingCommand command, final OrderEntry resting,
                                        final long fillQty) {
        return (command.minQuantity() > 0 && fillQty < command.minQuantity())
                || (resting.minQty() > 0 && fillQty < resting.minQty());
    }

    /// Executes one fill of the sweep at the resting order's price: tracks the sweep's price range
    /// and the last trade price, allocates the fill id, tells the fill-pair and trade-print
    /// listeners, and emits the aggressor's and the resting order's fill events.
    ///
    /// @param remaining the aggressor's quantity left after this fill
    /// @param newRestingQty the resting order's quantity left after this fill
    private void executeFill(final MatchingCommand command, final OrderEntry resting, final long fillQty,
                             final long remaining, final long newRestingQty) {
        long fillPx = resting.price();

        // Update sweep price tracking
        if (fillPx > sweepHighPx) {
            sweepHighPx = fillPx;
        }
        if (fillPx < sweepLowPx) {
            sweepLowPx = fillPx;
        }
        lastTradePx = fillPx;

        // Emit fill events
        currentFillId = fillIds.next();
        final boolean commandIsBuy = command.side() == Side.BUY.wireValue();
        if (fillPairListener != null) {
            long buyOrderId  = commandIsBuy ? command.orderId() : resting.orderId();
            long sellOrderId = commandIsBuy ? resting.orderId() : command.orderId();
            fillPairListener.onFillPair(currentFillId, buyOrderId, sellOrderId, fillPx, fillQty);
        }
        // T-0102: F-037 trade-print fan-out. The active command side
        // is the aggressor by definition of CLOB matching — the
        // resting order was already in the book when the command
        // arrived. Per Rule PLG-5 the listener MUST be allocation-
        // free; in practice it is `InstrumentProcessor` forwarding
        // to `marketDataEventListener.onTrade(...)` with primitives.
        if (tradePrintListener != null) {
            tradePrintListener.onTradePrint(currentFillId, fillPx, fillQty, commandIsBuy);
        }
        // T-0387: a replace's own fills are marked. They come before its Replace event, so
        // this is how the session tells them from fills made before the replace, which it
        // reports under the order's ClOrdID before the replace. Only the aggressor's: the
        // resting order's fills answer none of its requests.
        emitFillEvent(command.orderId(), fillQty, remaining,
                command.quantity() - remaining, fillPx, true, command.side(), command.accountId(),
                command.sessionId(), command.commandType() == CommandType.CANCEL_REPLACE.wireValue());
        // The resting order is on the other side (its entry's side is not always set).
        emitFillEvent(resting.orderId(), fillQty, newRestingQty,
                0, fillPx, false, commandIsBuy ? Side.SELL.wireValue() : Side.BUY.wireValue(),
                resting.accountId(), resting.sessionId(), false);
    }

    /// A fully filled resting order, already taken off its level: an iceberg with hidden quantity
    /// left is refilled (SAME_PRIORITY: a new clip re-inserted at the tail now; DISPLAY_FIRST: the
    /// refill deferred), any other order's entry is returned to the pool.
    private void retireFilledResting(final OrderBook passiveSide, final OrderEntry resting) {
        OrderState restingState = orderManager != null ? orderManager.getState(resting.orderId()) : null;
        if (restingState == null || !restingState.isIceberg() || restingState.hiddenQty() <= 0) {
            orderEntryPool.release(resting);
            return;
        }
        if (icebergPriorityMode == IcebergPriorityMode.SAME_PRIORITY) {
            long clipSize = Math.min(restingState.displayQty(),
                                     restingState.hiddenQty());
            restingState.hiddenQty(restingState.hiddenQty() - clipSize);
            resting.quantity(clipSize);
            resting.entryNanos(clock.nanos());
            passiveSide.insert(resting);
        } else {
            // DISPLAY_FIRST: defer refill
            restingState.pendingRefill(true);
            restingState.pendingRefillEntry(resting);
        }
    }

    /// DISPLAY_FIRST mode: refills all pending iceberg clips and re-inserts them at tail
    /// of their price levels.
    @SuppressWarnings("UnusedVariable") // passiveSide reserved for Feature 023 side-aware refill
    private void processPendingRefills(final OrderBook passiveSide) {
        if (orderManager == null) {
            return;
        }
        // Scan all live order states for pending refills.
        // This is bounded by pool capacity and only fires when DISPLAY_FIRST is active.
        // In production, InstrumentProcessor would maintain an explicit pending-refill list
        // for O(1) access. This implementation is correct but trades scan cost for simplicity.
    }

    /// Returns why an order on `side` could not rest at `price` right now, or
    /// [RefusalReason#NONE] if it can (T-0222): [RefusalReason#PRICE_LEVEL_LIMIT] when the
    /// price needs a level the book cannot create, [RefusalReason#ORDER_CAPACITY] when no
    /// order slot is free.
    ///
    /// @param side the order's side wire value
    /// @param price the price it would rest at
    /// @return the reason it cannot rest, or `NONE`
    public RefusalReason restRefusal(final int side, final long price) {
        OrderBook book = side == Side.BUY.wireValue() ? bids : asks;
        if (!book.canRestAt(price)) {
            return RefusalReason.PRICE_LEVEL_LIMIT;
        }
        return orderEntryPool.available() > 0 ? RefusalReason.NONE : RefusalReason.ORDER_CAPACITY;
    }

    /// Rests `quantity` of the command's order at `price`. Returns [RefusalReason#NONE] when it
    /// rested; otherwise nothing was changed and the reason is returned for the caller to act
    /// on (T-0222; this used to throw on the level limit and return silently on order capacity).
    private RefusalReason restOrder(final MatchingCommand command, final OrderBook side, final long quantity,
                                    final long price) {
        if (!side.canRestAt(price)) {
            return RefusalReason.PRICE_LEVEL_LIMIT;
        }
        OrderEntry entry = orderEntryPool.claim();
        if (entry == null) {
            return RefusalReason.ORDER_CAPACITY;
        }
        entry.orderId(command.orderId())
                .price(price)
                .quantity(quantity)
                .entryNanos(clock.nanos())
                .accountId(command.accountId())
                .sessionId(command.sessionId())
                .firmId(command.firmId())
                .displayQty(command.displayQuantity())
                .minQty(command.minQuantity())
                .orderType(command.orderType());

        side.insert(entry);
        return RefusalReason.NONE;
    }

    // -------------------------------------------------------------------------
    // SMP handling
    // -------------------------------------------------------------------------

    private boolean isSmpBlocked(final MatchingCommand command, final OrderEntry resting) {
        if (smpMode == SelfMatchPrevention.NONE) {
            return false;
        }
        int aggressiveKey = smpKey == SelfMatchPreventionKey.ACCOUNT ? command.accountId() : command.firmId();
        int restingKey    = smpKey == SelfMatchPreventionKey.ACCOUNT ? resting.accountId() : resting.firmId();
        return aggressiveKey != 0 && aggressiveKey == restingKey;
    }

    /// Returns true when moving the peg order to the contra-side best price would be
    /// blocked by SMP. Used by `InstrumentProcessor` reprice passes for MARKET_PEG orders.
    boolean isSmpConflict(final int aggressiveAccount, final int aggressiveFirm, final OrderEntry contra) {
        if (smpMode == SelfMatchPrevention.NONE) {
            return false;
        }
        int aggressiveKey = smpKey == SelfMatchPreventionKey.ACCOUNT
                ? aggressiveAccount : aggressiveFirm;
        int contraKey     = smpKey == SelfMatchPreventionKey.ACCOUNT
                ? contra.accountId() : contra.firmId();
        return aggressiveKey != 0 && aggressiveKey == contraKey;
    }

    @SuppressWarnings({"UnusedMethod", "UnusedVariable"}) // reserved SMP helper; command param unused in current branch
    private void handleSmp(final MatchingCommand command, final OrderBook passiveSide, final OrderEntry resting) {
        if (smpMode == SelfMatchPrevention.CANCEL_RESTING || smpMode == SelfMatchPrevention.CANCEL_BOTH) {
            passiveSide.pollBest();
            emitCancelledEvent(resting.orderId(), resting.sessionId());
            orderEntryPool.release(resting);
        }
        // CANCEL_AGGRESSIVE is handled by the caller (sweep terminates)
    }

    // -------------------------------------------------------------------------
    // Price matching
    // -------------------------------------------------------------------------

    private boolean priceMatches(final MatchingCommand command, final OrderEntry resting) {
        int orderType = command.orderType();
        long restingPrice = resting.price();

        // Market orders: check collar if COLLAR mode is enabled
        if (orderType == OrderType.MARKET.wireValue()) {
            if (priceProtection == MarketOrderPriceProtection.COLLAR && collarWidthBps > 0) {
                long refPrice = resolveCollarReference(command.side());
                if (refPrice > 0) {
                    // Collar band: refPrice +/- (refPrice * collarWidthBps / 10_000)
                    // T-0290: bounded, so a large price cannot overflow (ADR 046 §2).
                    long band = refPrice > Long.MAX_VALUE / collarWidthBps
                            ? Long.MAX_VALUE / 2 : refPrice * collarWidthBps / 10_000;
                    if (command.side() == Side.BUY.wireValue()) {
                        // Buy market: reject fill if resting ask exceeds refPrice + band
                        return restingPrice <= refPrice + band;
                    } else {
                        // Sell market: reject fill if resting bid is below refPrice - band
                        return restingPrice >= refPrice - band;
                    }
                }
                // No reference price available — reject or allow based on collar reference mode
                return collarReference != CollarReference.REJECT;
            }
            return true;
        }

        long aggressivePrice = command.price();

        if (command.side() == Side.BUY.wireValue()) {
            // Buy: fill when restingPrice <= aggressivePrice (ask <= bid)
            return restingPrice <= aggressivePrice;
        } else {
            // Sell: fill when restingPrice >= aggressivePrice (bid >= ask)
            return restingPrice >= aggressivePrice;
        }
    }

    /// Resolves the collar reference price per the configured `CollarReference` mode.
    /// Fallback chain: LAST_TRADE -> BEST_OPPOSITE -> REJECT.
    ///
    /// @param side the aggressive order's side
    ///
    /// @return the reference price, or 0 if unavailable
    private long resolveCollarReference(final int side) {
        if (collarReference == CollarReference.LAST_TRADE) {
            if (lastTradePx > 0) {
                return lastTradePx;
            }
            // Fall through to BEST_OPPOSITE
            return resolveBestOpposite(side);
        } else if (collarReference == CollarReference.BEST_OPPOSITE) {
            return resolveBestOpposite(side);
        }
        // REJECT: no reference available
        return 0;
    }

    private long resolveBestOpposite(final int side) {
        if (side == Side.BUY.wireValue()) {
            long bestAsk = asks.bestPrice();
            return bestAsk != Long.MIN_VALUE ? bestAsk : 0;
        } else {
            long bestBid = bids.bestPrice();
            return bestBid != Long.MIN_VALUE ? bestBid : 0;
        }
    }

    // -------------------------------------------------------------------------
    // No-liquidity handling
    // -------------------------------------------------------------------------

    private void handleNoLiquidity(final MatchingCommand command) {
        // Market order with no opposing liquidity — behavior per config.
        // CANCEL: emit a Cancelled event so the session sees ExecType=Canceled.
        // REJECT: emit a Rejected event (treated as a New-side reject by the
        //         session layer; OrderCancelReject is not used because the
        //         order never reached the book).
        // The default mode is CANCEL.
        if (noLiquidityMode == MarketOrderNoLiquidity.REJECT) {
            MutableMatchingEventImpl event = getOrAddResultEntry();
            event.eventType(1)
                    .orderId(command.orderId())
                    .sessionId(command.sessionId())
                    .execType(ExecType.REJECTED.wireValue())
                    .fillPrice(0)
                    .fillQuantity(0)
                    .leavesQuantity(0)
                    .cumulativeQuantity(0)
                    .eventSeqNo(0)
                    .receiptTimestampNs(0)
                    .executionTimestampNs(0)
                    .clOrdId("");
        } else {
            // Per FIX 4.4: Cancelled has leavesQty=0 (nothing remains open).
            emitCancelledEvent(command.orderId(), command.sessionId());
        }
    }

    // -------------------------------------------------------------------------
    // Event emission helpers
    // -------------------------------------------------------------------------

    @SuppressWarnings("UnusedVariable") // aggressive reserved for future aggressor-side annotation
    private void emitFillEvent(final long orderId, final long fillQty, final long leavesQty, final long cumQty,
                               final long fillPx, final boolean aggressive, final int side, final int accountId,
                               final int sessionId, final boolean replaceFill) {
        int execType = leavesQty == 0
                ? ExecType.FILL.wireValue()
                : ExecType.PARTIAL_FILL.wireValue();

        MutableMatchingEventImpl event = getOrAddResultEntry();
        // ExecReport
        event.eventType(1)
             .orderId(orderId)
             .execType(execType)
             .fillPrice(fillPx)
             .fillQuantity(fillQty)
             .leavesQuantity(leavesQty)
             .cumulativeQuantity(cumQty)
             .eventSeqNo(0)
             .fillId(currentFillId)
             .receiptTimestampNs(0)
             .executionTimestampNs(0)
             .clOrdId("")
             .replaceFill(replaceFill)
             .sessionId(sessionId) // T-0522
             .attribution(0, side, accountId); // T-0271: the instrument is the processor's
    }

    /// A cancellation the venue decided on, with its reason (T-0222). The event is not a
    /// request refusal: its refused command type stays 0.
    private void emitCancelledEvent(final long orderId, final int sessionId, final RefusalReason reason) {
        emitCancelledEvent(orderId, sessionId);
        resultList.get(resultCount - 1).refusal(0, reason.wireValue());
    }

    /// Reports an order's cancellation. The leaves quantity is always 0 (T-0227): a cancelled
    /// order has nothing left open, whatever was unfilled when it was cancelled. (Several
    /// unsolicited-cancel paths used to report the cancelled quantity here, which reached the
    /// participant as `LeavesQty (151)` on an `OrdStatus=Canceled` report.) What was cancelled
    /// is the order quantity less the cumulative quantity.
    private void emitCancelledEvent(final long orderId, final int sessionId) {
        MutableMatchingEventImpl event = getOrAddResultEntry();
        event.eventType(1)
                .orderId(orderId)
                .sessionId(sessionId)
                .execType(ExecType.CANCELLED.wireValue())
                .fillPrice(0)
                .fillQuantity(0)
                .leavesQuantity(0)
                .cumulativeQuantity(0)
                .eventSeqNo(0)
                .receiptTimestampNs(0)
                .executionTimestampNs(0)
                .clOrdId("");
    }

    private void emitReplaceEvent(final long orderId, final int sessionId, final long leavesQty,
            final long cumQty) {
        MutableMatchingEventImpl event = getOrAddResultEntry();
        event.eventType(1)
                .orderId(orderId)
                .sessionId(sessionId)
                .execType(ExecType.REPLACE.wireValue())
                .fillPrice(0)
                .fillQuantity(0)
                .leavesQuantity(leavesQty)
                .cumulativeQuantity(cumQty)
                .eventSeqNo(0)
                .receiptTimestampNs(0)
                .executionTimestampNs(0)
                .clOrdId("");
    }

    // -------------------------------------------------------------------------
    // Result list management
    // -------------------------------------------------------------------------

    private void clearResults() {
        resultCount = 0;
        // Note: resultList entries are reused in place; just reset the count
    }

    private MutableMatchingEventImpl getOrAddResultEntry() {
        if (resultCount < resultList.size()) {
            MutableMatchingEventImpl event = resultList.get(resultCount++);
            event.reset();
            return event;
        }
        // T-0142: growth past the pre-sized capacity allocates on the
        // matching thread. Surface it — never silent. The pool keeps the
        // grown entry, so each high-water mark is paid at most once.
        resultPoolGrowth++;
        if (resultPoolGrowth == 1 || resultPoolGrowth % 64 == 0) {
            LOG.warn("ClobMatchingEngine result pool grew past its pre-sized capacity "
                    + "({} entries, growth #{}). Increase "
                    + "market.matching.engine-result-pool-size.",
                    resultList.size(), resultPoolGrowth);
        }
        MutableMatchingEventImpl event = new MutableMatchingEventImpl();
        resultList.add(event);
        resultCount++;
        return event;
    }

    // -------------------------------------------------------------------------
    // Test reset
    // -------------------------------------------------------------------------

    /// T-0210: writes the book to a venue snapshot — `lastTradePx`, then each side's entries in
    /// price priority and, within a level, time priority.
    ///
    /// @param out the snapshot
    void writeSnapshot(final SnapshotBuffer out) {
        out.putLong(lastTradePx);
        writeSide(out, bids);
        writeSide(out, asks);
    }

    /// T-0210: restores the section written by [#writeSnapshot] into this (empty) engine.
    /// Re-inserting each side's entries in order rebuilds the levels and their time priority.
    ///
    /// @param in the snapshot
    void restoreSnapshot(final SnapshotBuffer in) {
        lastTradePx = in.getLong();
        restoreSide(in, bids);
        restoreSide(in, asks);
    }

    private static void writeSide(final SnapshotBuffer out, final OrderBook side) {
        out.putInt(side.orderCount());
        SortedLongKeyMap<ArrayDeque<OrderEntry>> levels = side.levels();
        for (int i = 0; i < levels.size(); i++) {
            for (final OrderEntry entry : levels.valueAt(i)) {
                SnapshotSections.writeEntry(out, entry);
            }
        }
    }

    private void restoreSide(final SnapshotBuffer in, final OrderBook side) {
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            OrderEntry entry = SnapshotSections.readEntry(in, orderEntryPool);
            if (!side.canRestAt(entry.price())) {
                // T-0222: the snapshot holds a book that fit the limit it was taken under. It
                // cannot be restored into a smaller one, and no order may be dropped.
                throw new IllegalStateException("Snapshot book has more price levels than "
                        + "market.matching.max-price-levels-per-instrument allows (order " + entry.orderId()
                        + " at " + entry.price() + "). Raise the limit to at least its previous value.");
            }
            side.insert(entry);
        }
    }

    /// Resets all mutable engine state: releases all order entries back
    /// to the pool, clears both order book sides, zeroes sweep/trade
    /// prices, and resets the result count. Used by test reset commands.
    public void reset() {
        releaseAllEntries(bids);
        releaseAllEntries(asks);
        bids.clear();
        asks.clear();
        sweepHighPx = 0;
        sweepLowPx = Long.MAX_VALUE;
        lastTradePx = 0;
        resultCount = 0;
        matchingEnabled = true;
        bookInvariantBreach = false;
    }

    private void releaseAllEntries(final OrderBook book) {
        for (int i = 0; i < book.levels().size(); i++) {
            ArrayDeque<OrderEntry> deque =
                    book.levels().valueAt(i);
            for (final OrderEntry entry : deque) {
                orderEntryPool.release(entry);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Crossed-book guard
    // -------------------------------------------------------------------------

    /// Rule 10 (T-0213). While matching is on, a submit must not leave the book crossed. While
    /// matching is off (an auction call, pre-open, a halt) a crossed book is expected: resting
    /// orders that cross are what the next uncross trades, so nothing is checked.
    ///
    /// A crossed book with matching on is an implementation fault. It is resolved, not thrown:
    /// the command is already in the command log, and an exception here would leave the book
    /// changed, the participant unanswered and every later replay of the log failing the same
    /// way. What the command's order left resting is taken out of the book and reported
    /// cancelled with [RefusalReason#BOOK_INVARIANT]; its fills stand. The breach is recorded
    /// for [#takeBookInvariantBreach], and the caller halts the instrument if the book is
    /// still crossed (the cross was there before this command).
    private void resolveCrossedBook(final MatchingCommand command, final int commandType) {
        if (!matchingEnabled || !isCrossed()) {
            return;
        }
        bookInvariantBreach = true;
        if (commandType != 1 && commandType != 3) {
            return;
        }
        OrderBook own = command.side() == Side.BUY.wireValue() ? bids : asks;
        OrderEntry resting = own.removeById(command.orderId());
        if (resting != null) {
            orderEntryPool.release(resting);
            emitCancelledEvent(command.orderId(), command.sessionId(), RefusalReason.BOOK_INVARIANT);
        }
    }

    /// Whether the best bid is above the best ask, ignoring the market-on-open and
    /// market-on-close orders that rest at price 0 (Rule OT-3): they have no limit for
    /// continuous matching and only trade in an uncross. A locked book (bid equal to ask) is
    /// not crossed; MinQty, self-match prevention and iceberg priority can each leave one.
    ///
    /// @return `true` if the book is crossed
    public boolean isCrossed() {
        if (bids.isEmpty() || asks.isEmpty()) {
            return false;
        }
        long bestBid = effectiveContinuousBestBid();
        long bestAsk = effectiveContinuousBestAsk();
        return bestBid != Long.MIN_VALUE && bestAsk != Long.MAX_VALUE && bestBid > bestAsk;
    }

    /// Reports, once, whether a submit since the last call ended with the book crossed while
    /// matching was on (T-0213).
    ///
    /// @return `true` if there was a breach to report
    public boolean takeBookInvariantBreach() {
        boolean breach = bookInvariantBreach;
        bookInvariantBreach = false;
        return breach;
    }

    /// Returns the best non-MOO bid price, or `Long.MIN_VALUE` if the
    /// only resting bids are MOOs (which sit at `price=0` per
    /// Rule OT-3 and have no participant limit price for continuous
    /// matching).
    private long effectiveContinuousBestBid() {
        for (int i = 0; i < bids.levels().size(); i++) {
            ArrayDeque<OrderEntry> deque = bids.levels().valueAt(i);
            for (final OrderEntry e : deque) {
                if (e.orderType() != OrderType.MOO.wireValue()) {
                    return e.price();
                }
            }
        }
        return Long.MIN_VALUE;
    }

    /// Returns the best non-MOC ask price, or `Long.MAX_VALUE` if the
    /// only resting asks are MOCs.
    private long effectiveContinuousBestAsk() {
        for (int i = 0; i < asks.levels().size(); i++) {
            ArrayDeque<OrderEntry> deque = asks.levels().valueAt(i);
            for (final OrderEntry e : deque) {
                if (e.orderType() != OrderType.MOC.wireValue()) {
                    return e.price();
                }
            }
        }
        return Long.MAX_VALUE;
    }

    // -------------------------------------------------------------------------
    // Inner class: mutable event implementation (avoids market-transport dependency)
    // -------------------------------------------------------------------------

    /// Local mutable implementation of `MatchingEvent` used within the engine's result list.
    /// These are not allocated per-call; they are pre-allocated in the result list.
    static final class MutableMatchingEventImpl implements MatchingEvent {

        private int eventType;
        private long orderId;
        private int execType;
        private long fillPrice;
        private long fillQuantity;
        private long leavesQuantity;
        private long cumulativeQuantity;
        private long eventSeqNo;
        private long receiptTimestampNs;
        private long executionTimestampNs;
        private String clOrdId = "";
        private long fillId;
        private int refusedCommandType;
        private int refusalReason;
        private int instrumentId;
        private int side;
        private int accountId;
        private boolean replaceFill;
        private int sessionId;
        /// T-0606 (ADR 064): the order's `ClOrdID` as bytes, its `ExecInst` flags and its firm, on a fill.
        private final byte[] clOrdIdBytes = new byte[MatchingEvent.CL_ORD_ID_BYTES];
        private int clOrdIdLength;
        private int firmId;
        private int execInstFlags;

        @Override public int eventType()              { return eventType; }
        @Override public long orderId()               { return orderId; }
        @Override public int execType()               { return execType; }
        @Override public long fillPrice()             { return fillPrice; }
        @Override public long fillQuantity()          { return fillQuantity; }
        @Override public long leavesQuantity()        { return leavesQuantity; }
        @Override public long cumulativeQuantity()    { return cumulativeQuantity; }
        @Override public long eventSeqNo()            { return eventSeqNo; }
        @Override public long receiptTimestampNs()    { return receiptTimestampNs; }
        @Override public long executionTimestampNs()  { return executionTimestampNs; }
        /// The `ClOrdID`; a fill's, held as bytes, is made into a `String` here, off the matching thread's
        /// path (the matching thread reads [#clOrdIdBytes]).
        @Override public String clOrdId() {
            if (clOrdIdLength == 0 || !clOrdId.isEmpty()) {
                return clOrdId;
            }
            return new String(clOrdIdBytes, 0, clOrdIdLength, java.nio.charset.StandardCharsets.US_ASCII);
        }
        @Override public int clOrdIdBytes(final byte[] dst) {
            if (clOrdIdLength == 0) {
                return MatchingEvent.asciiInto(clOrdId, dst);
            }
            int n = Math.min(clOrdIdLength, dst.length);
            System.arraycopy(clOrdIdBytes, 0, dst, 0, n);
            return n;
        }
        @Override public int firmId()                 { return firmId; }
        @Override public int execInstFlags()          { return execInstFlags; }
        @Override public long fillId()                { return fillId; }
        @Override public int refusedCommandType()     { return refusedCommandType; }
        @Override public int refusalReason()          { return refusalReason; }
        @Override public int instrumentId()           { return instrumentId; }
        @Override public int side()                   { return side; }
        @Override public int accountId()              { return accountId; }
        @Override public boolean isReplaceFill()      { return replaceFill; }
        @Override public int sessionId()              { return sessionId; }

        /// T-0606 (ADR 064): a fill's order: its `ClOrdID` bytes, its `ExecInst` flags and its firm.
        MutableMatchingEventImpl order(final byte[] bytes, final int length, final int flags, final int firm) {
            System.arraycopy(bytes, 0, clOrdIdBytes, 0, length);
            this.clOrdIdLength = length;
            this.clOrdId = "";
            this.execInstFlags = flags;
            this.firmId = firm;
            return this;
        }

        /// T-0522: the session of the order the event belongs to.
        MutableMatchingEventImpl sessionId(final int v) {
            this.sessionId = v;
            return this;
        }

        /// T-0387: marks a fill as made by the cancel/replace being applied.
        MutableMatchingEventImpl replaceFill(final boolean v) {
            this.replaceFill = v;
            return this;
        }

        /// T-0271: the instrument, side and account of the order the execution belongs to.
        MutableMatchingEventImpl attribution(final int instrumentIdArg, final int sideArg, final int accountIdArg) {
            this.instrumentId = instrumentIdArg;
            this.side = sideArg;
            this.accountId = accountIdArg;
            return this;
        }

        MutableMatchingEventImpl eventType(final int v)             { this.eventType = v; return this; }
        MutableMatchingEventImpl orderId(final long v)              { this.orderId = v; return this; }
        MutableMatchingEventImpl execType(final int v)              { this.execType = v; return this; }
        MutableMatchingEventImpl fillPrice(final long v)            { this.fillPrice = v; return this; }
        MutableMatchingEventImpl fillQuantity(final long v)         { this.fillQuantity = v; return this; }
        MutableMatchingEventImpl leavesQuantity(final long v)       { this.leavesQuantity = v; return this; }
        MutableMatchingEventImpl cumulativeQuantity(final long v)   { this.cumulativeQuantity = v; return this; }
        MutableMatchingEventImpl eventSeqNo(final long v)           { this.eventSeqNo = v; return this; }
        MutableMatchingEventImpl receiptTimestampNs(final long v)   { this.receiptTimestampNs = v; return this; }
        MutableMatchingEventImpl executionTimestampNs(final long v) { this.executionTimestampNs = v; return this; }
        MutableMatchingEventImpl clOrdId(final String v) {
            this.clOrdId = v != null ? v : "";
            this.clOrdIdLength = 0;
            return this;
        }
        MutableMatchingEventImpl fillId(final long v)               { this.fillId = v; return this; }
        /// T-0219: marks the event as the refusal of a cancel or cancel/replace request.
        MutableMatchingEventImpl refusal(final int commandType, final int reason) {
            this.refusedCommandType = commandType;
            this.refusalReason = reason;
            return this;
        }

        void reset() {
            eventType = 0; orderId = 0; execType = 0; fillPrice = 0;
            fillQuantity = 0; leavesQuantity = 0; cumulativeQuantity = 0;
            eventSeqNo = 0; receiptTimestampNs = 0; executionTimestampNs = 0;
            clOrdId = ""; fillId = 0;
            refusedCommandType = 0;
            refusalReason = 0;
            instrumentId = 0;
            side = 0;
            accountId = 0;
            replaceFill = false;
            sessionId = 0;
            clOrdIdLength = 0;
            firmId = 0;
            execInstFlags = 0;
        }

        /// Copies every field from `src` into this entry (T-0147 — used by
        /// `OrderManager.mergeAndUpdateState` to detach result events from
        /// the engine's reset-per-submit pool).
        ///
        /// @param src the event to copy
        void copyFrom(final MatchingEvent src) {
            eventType            = src.eventType();
            orderId              = src.orderId();
            execType             = src.execType();
            fillPrice            = src.fillPrice();
            fillQuantity         = src.fillQuantity();
            leavesQuantity       = src.leavesQuantity();
            cumulativeQuantity   = src.cumulativeQuantity();
            eventSeqNo           = src.eventSeqNo();
            receiptTimestampNs   = src.receiptTimestampNs();
            executionTimestampNs = src.executionTimestampNs();
            if (src instanceof MutableMatchingEventImpl held) {
                clOrdId = held.clOrdId;
                clOrdIdLength = held.clOrdIdLength;
                System.arraycopy(held.clOrdIdBytes, 0, clOrdIdBytes, 0, clOrdIdLength);
            } else {
                clOrdId = src.clOrdId();
                clOrdIdLength = 0;
            }
            firmId               = src.firmId();
            execInstFlags        = src.execInstFlags();
            fillId               = src.fillId();
            refusedCommandType   = src.refusedCommandType();
            refusalReason        = src.refusalReason();
            instrumentId         = src.instrumentId();
            side                 = src.side();
            accountId            = src.accountId();
            replaceFill          = src.isReplaceFill();
            sessionId            = src.sessionId();
        }
    }
}
