package com.soliscode.market.matching;

import java.util.ArrayDeque;

import com.soliscode.market.api.AuctionResult;
import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.SortedLongKeyMap;

/// Stateless `AuctionStrategy`: max-volume with midpoint tie-breaking (Rule AU-3). Feature 016.
///
/// Delegates to `MaxVolumeAuctionStrategy` for the volume computation;
/// overrides tie-breaking to prefer the midpoint of the bid/ask spread.
///
/// Thread safety: stateless; safe to share across instruments.
public final class MaxVolumeMidpointAuctionStrategy implements AuctionStrategy {

    /// Singleton instance (stateless).
    public static final MaxVolumeMidpointAuctionStrategy INSTANCE = new MaxVolumeMidpointAuctionStrategy();

    private MaxVolumeMidpointAuctionStrategy() {}

    @Override
    public AuctionResult uncross(
            final SortedLongKeyMap<ArrayDeque<?>> bids,
            final SortedLongKeyMap<ArrayDeque<?>> asks,
            final long referencePrice) {

        if (bids.isEmpty()
                || asks.isEmpty()) {
            return new MutableAuctionResult();
        }

        long bestBid = Long.MAX_VALUE - bids.firstKey();
        long bestAsk = asks.firstKey();
        long midpoint = (bestBid + bestAsk) / 2;

        // Delegate to MaxVolume with midpoint as reference price for tie-breaking
        return MaxVolumeAuctionStrategy.INSTANCE.uncross(bids, asks, midpoint);
    }
}
