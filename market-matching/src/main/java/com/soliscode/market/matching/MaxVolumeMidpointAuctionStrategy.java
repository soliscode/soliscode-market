/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
        return uncross(bids, asks, referencePrice, 1L);
    }

    /// T-0290 (ADR 046): the midpoint is rounded to the instrument's tick, to the nearest tick and
    /// on a tie to the lower price, so every price the venue derives is on the tick. The midpoint
    /// only breaks ties; the clearing price is always one of the book's prices.
    @Override
    public AuctionResult uncross(
            final SortedLongKeyMap<ArrayDeque<?>> bids,
            final SortedLongKeyMap<ArrayDeque<?>> asks,
            final long referencePrice,
            final long tick) {

        if (bids.isEmpty()
                || asks.isEmpty()) {
            return new MutableAuctionResult();
        }

        long bestBid = Long.MAX_VALUE - bids.firstKey();
        long bestAsk = asks.firstKey();
        long midpoint = midpointOnTick(bestBid, bestAsk, tick);

        // Delegate to MaxVolume with midpoint as reference price for tie-breaking
        return MaxVolumeAuctionStrategy.INSTANCE.uncross(bids, asks, midpoint);
    }

    /// The midpoint of two prices, rounded to the nearest price on the tick; on a tie, the lower.
    ///
    /// @param a    one price
    /// @param b    the other price
    /// @param tick the tick (1 or more)
    /// @return the rounded midpoint
    static long midpointOnTick(final long a, final long b, final long tick) {
        long lo = Math.min(a, b);
        long hi = Math.max(a, b);
        long floorMid = lo + (hi - lo) / 2;
        boolean half = (hi - lo) % 2 != 0;
        long t = Math.max(1L, tick);
        long below = Math.floorDiv(floorMid, t) * t;
        // Distances in half units, so a midpoint half a unit above a whole unit compares exactly.
        long fromBelow = 2 * (floorMid - below) + (half ? 1 : 0);
        long fromAbove = 2 * t - fromBelow;
        return fromAbove < fromBelow ? below + t : below;
    }
}
