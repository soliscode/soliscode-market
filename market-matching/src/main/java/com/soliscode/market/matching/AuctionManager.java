package com.soliscode.market.matching;

import java.util.ArrayDeque;

import com.soliscode.market.api.AuctionResult;
import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.SortedLongKeyMap;

/// Orchestrates auction lifecycle for a single instrument. Feature 016.
///
/// Called by `InstrumentProcessor` when the instrument transitions to an
/// uncrossing phase (OPENING_AUCTION, CLOSING_AUCTION, or INTRADAY_AUCTION).
///
/// Thread safety: NOT thread-safe. Single-threaded access from the matching thread only.
public class AuctionManager {

    private final AuctionStrategy strategy;
    private final ClosingPriceStore closingPriceStore;
    private final int instrumentId;

    /// Creates an auction manager for one instrument.
    ///
    /// @param strategyArg the uncrossing algorithm to apply
    /// @param closingPriceStoreArg store for the auction result price
    /// @param instrumentIdArg the instrument this manager owns
    public AuctionManager(final AuctionStrategy strategyArg, final ClosingPriceStore closingPriceStoreArg,
                          final int instrumentIdArg) {
        this.strategy = strategyArg;
        this.closingPriceStore = closingPriceStoreArg;
        this.instrumentId = instrumentIdArg;
    }

    /// Executes the uncrossing. Called by `InstrumentProcessor` after the state
    /// transitions to a collecting -> uncrossing sub-phase.
    ///
    /// Steps:
    ///
    ///   - Calls `AuctionStrategy.uncross(SortedLongKeyMap, SortedLongKeyMap, long)`.
    ///   - Returns the result so the processor can apply fills via synthetic commands.
    ///   - For CLOSING_AUCTION: records the execution price in `ClosingPriceStore`.
    ///
    ///
    /// @param bids bid order book (read-only; strategy must not modify)
    /// @param asks ask order book (read-only; strategy must not modify)
    /// @param referencePrice last trade price for tiebreaking; 0 if unavailable
    /// @param isClosingAuction whether this is a closing auction (updates closing price store)
    ///
    /// @return the uncrossing result; `AuctionResult.hasCrossing()` is false when no fills
    @SuppressWarnings({"unchecked", "rawtypes"})
    public AuctionResult runAuction(final OrderBook bids, final OrderBook asks, final long referencePrice,
                                    final boolean isClosingAuction) {
        // The AuctionStrategy interface uses SortedLongKeyMap<ArrayDeque<?>> for generality.
        // Our OrderBook holds SortedLongKeyMap<ArrayDeque<OrderEntry>>. The cast is safe:
        // the strategy treats entries as Object and does not write to the map.
        SortedLongKeyMap<ArrayDeque<?>> bidMap = (SortedLongKeyMap) bids.levels();
        SortedLongKeyMap<ArrayDeque<?>> askMap = (SortedLongKeyMap) asks.levels();

        AuctionResult result = strategy.uncross(bidMap, askMap, referencePrice);

        if (result.hasCrossing()
                && isClosingAuction) {
            closingPriceStore.set(instrumentId, result.executionPrice());
        }

        return result;
    }
}
