package com.soliscode.market.matching;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import com.soliscode.market.api.AuctionResult;
import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.SortedLongKeyMap;

/// Stateless `AuctionStrategy`: max-volume price selection with minimum-surplus /
/// reference-price / high-price tie-breaking (Rule AU-2). Feature 016.
///
/// Thread safety: stateless; safe to share across instruments.
public final class MaxVolumeAuctionStrategy implements AuctionStrategy {

    /// Singleton instance (stateless).
    public static final MaxVolumeAuctionStrategy INSTANCE = new MaxVolumeAuctionStrategy();

    private MaxVolumeAuctionStrategy() {}

    @Override
    public AuctionResult uncross(
            final SortedLongKeyMap<ArrayDeque<?>> bids,
            final SortedLongKeyMap<ArrayDeque<?>> asks,
            final long referencePrice) {

        MutableAuctionResult result = new MutableAuctionResult();

        if (bids.isEmpty()
            || asks.isEmpty()) {
            return result;
        }

        // Best bid (bids use inverted keys: key = Long.MAX_VALUE - price)
        long bestBidKey = bids.firstKey();
        long bestBid = Long.MAX_VALUE - bestBidKey;
        long bestAsk = asks.firstKey(); // asks use price directly as key

        // F-035 / Rule OT-3 — MOO buy and MOO/MOC sell have effective
        // prices of `Long.MAX_VALUE` / `Long.MIN_VALUE` regardless of
        // their resting `price=0` book level. The naive
        // `bestBid < bestAsk` short-circuit would mistakenly conclude
        // "no crossing" when the only buy is an MOO resting at price 0
        // facing a LIMIT sell at the auction's reasonable clearing
        // price. Promote the resting bestBid / bestAsk to their
        // effective values when MOO/MOC entries sit at the top of the
        // book before applying the cross gate.
        long effectiveBestBid = bestBid;
        long effectiveBestAsk = bestAsk;
        if (hasAuctionMarketOrder(bids, Side.BUY.wireValue())) {
            effectiveBestBid = Long.MAX_VALUE;
        }
        if (hasAuctionMarketOrder(asks, Side.SELL.wireValue())) {
            effectiveBestAsk = Long.MIN_VALUE;
        }

        if (effectiveBestBid < effectiveBestAsk) {
            return result; // No crossing
        }

        // Find the execution price that maximises volume
        // Scan all candidate prices between bestAsk and bestBid (inclusive)
        // For each price P: executableVolume(P) = min(cumBidQty(P), cumAskQty(P))
        // where cumBidQty(P) = sum of qty for all bid prices >= P
        //       cumAskQty(P) = sum of qty for all ask prices <= P

        long bestVolume = 0;
        long execPrice = 0;

        // Candidate execution prices are every crossing bid and ask level.
        // The earlier per-level cumulative-quantity walk has been removed —
        // `cumulativeBidQty` / `cumulativeAskQty` (called per candidate below)
        // each perform their own walk including F-035 Rule OT-3
        // effective-price substitution for MOO/MOC entries with `price=0`.
        //
        // F-035 / Rule OT-3 — the candidate predicates use
        // `effectiveBestAsk` / `effectiveBestBid` so MOO/MOC entries
        // (which sit at `price=0` in the book but have effective
        // prices of `±Long.MAX_VALUE`) do not artificially restrict
        // the candidate-price set.
        long[] candidatePrices = new long[bids.size() + asks.size()];
        int candidateCount = 0;

        for (int i = 0; i < bids.size(); i++) {
            long p = Long.MAX_VALUE - bids.keyAt(i);
            if (p >= effectiveBestAsk) {
                candidatePrices[candidateCount++] = p;
            }
        }
        for (int i = 0; i < asks.size(); i++) {
            long p = asks.keyAt(i);
            if (p <= effectiveBestBid) {
                candidatePrices[candidateCount++] = p;
            }
        }

        for (int c = 0; c < candidateCount; c++) {
            long p = candidatePrices[c];
            long bidQty = cumulativeBidQty(bids, p);
            long askQty = cumulativeAskQty(asks, p);
            long vol = Math.min(bidQty, askQty);
            if (vol > bestVolume || (vol == bestVolume && bestVolumePrice(vol, p, execPrice, referencePrice))) {
                bestVolume = vol;
                execPrice = p;
            }
        }

        if (bestVolume == 0) {
            return result;
        }

        result.setExecution(execPrice, bestVolume);

        // Build fill pairs (simplified: match top-of-book against each other)
        buildFills(result, bids, asks, execPrice, bestVolume);

        return result;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// Returns `true` if any resting entry on the given book is an
    /// auction-only market order (MOO buy or MOC sell) — these have
    /// effective prices of ±`Long.MAX_VALUE` per Rule OT-3 and must
    /// participate in the cross even though their stored book price
    /// is `0`.
    private boolean hasAuctionMarketOrder(final SortedLongKeyMap<ArrayDeque<?>> book, final int sideWireValue) {
        for (int i = 0; i < book.size(); i++) {
            @SuppressWarnings("unchecked")
            ArrayDeque<OrderEntry> deque = (ArrayDeque<OrderEntry>) book.valueAt(i);
            for (final Object obj : deque) {
                OrderEntry oe = (OrderEntry) obj;
                int ot = oe.orderType();
                if (sideWireValue == Side.BUY.wireValue()) {
                    if (ot == OrderType.MOO.wireValue()) {
                        return true;
                    }
                } else {
                    if (ot == OrderType.MOC.wireValue()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private long cumulativeBidQty(final SortedLongKeyMap<ArrayDeque<?>> bids, final long atOrAbovePrice) {
        // F-035 / Rule OT-3 — use AuctionPriceUtil.effectivePriceFor so MOO
        // buy entries (price=0 in the book) contribute to the aggregate at
        // every candidate clearing price. Per-entry walk required because
        // effective price differs by orderType, not by book-level price.
        long total = 0;
        int buyWire = Side.BUY.wireValue();
        for (int i = 0; i < bids.size(); i++) {
            @SuppressWarnings("unchecked")
            ArrayDeque<OrderEntry> deque = (ArrayDeque<OrderEntry>) bids.valueAt(i);
            for (final Object obj : deque) {
                OrderEntry oe = (OrderEntry) obj;
                long effPx = AuctionPriceUtil.effectivePriceFor(oe, buyWire);
                if (effPx >= atOrAbovePrice) {
                    total += oe.displayQty() > 0 ? oe.displayQty() : oe.quantity();
                }
            }
        }
        return total;
    }

    private long cumulativeAskQty(final SortedLongKeyMap<ArrayDeque<?>> asks, final long atOrBelowPrice) {
        // F-035 / Rule OT-3 — see cumulativeBidQty; symmetric for sell-side
        // MOO/MOC.
        long total = 0;
        int sellWire = Side.SELL.wireValue();
        for (int i = 0; i < asks.size(); i++) {
            @SuppressWarnings("unchecked")
            ArrayDeque<OrderEntry> deque = (ArrayDeque<OrderEntry>) asks.valueAt(i);
            for (final Object obj : deque) {
                OrderEntry oe = (OrderEntry) obj;
                long effPx = AuctionPriceUtil.effectivePriceFor(oe, sellWire);
                if (effPx <= atOrBelowPrice) {
                    total += oe.displayQty() > 0 ? oe.displayQty() : oe.quantity();
                }
            }
        }
        return total;
    }

    /// Tie-breaking: prefer price closest to reference, then higher price.
    @SuppressWarnings("UnusedVariable") // vol reserved for volume-aware tiebreak
    private boolean bestVolumePrice(final long vol, final long candidate, final long current, final long refPx) {
        if (refPx > 0) {
            long distCandidate = Math.abs(candidate - refPx);
            long distCurrent   = Math.abs(current - refPx);
            if (distCandidate != distCurrent) {
                return distCandidate < distCurrent;
            }
        }
        return candidate > current; // higher price wins on tie
    }

    @SuppressWarnings("unchecked")
    private void buildFills(final MutableAuctionResult result,
                            final SortedLongKeyMap<ArrayDeque<?>> bids,
                            final SortedLongKeyMap<ArrayDeque<?>> asks,
                            final long execPrice, final long totalQty) {
        long remaining = totalQty;

        // Collect participating bid orders (effective price >= execPrice).
        // F-035 / Rule OT-3 — MOO buy contributes at any execPrice via
        // AuctionPriceUtil substitution.
        int buyWire = Side.BUY.wireValue();
        List<OrderEntry> bidOrders = new ArrayList<>();
        for (int i = 0; i < bids.size() && remaining > 0; i++) {
            ArrayDeque<OrderEntry> deque = (ArrayDeque<OrderEntry>) bids.valueAt(i);
            for (final OrderEntry oe : deque) {
                long effPx = AuctionPriceUtil.effectivePriceFor(oe, buyWire);
                if (effPx >= execPrice) {
                    bidOrders.add(oe);
                }
            }
        }

        int sellWire = Side.SELL.wireValue();
        List<OrderEntry> askOrders = new ArrayList<>();
        for (int i = 0; i < asks.size() && remaining > 0; i++) {
            ArrayDeque<OrderEntry> deque = (ArrayDeque<OrderEntry>) asks.valueAt(i);
            for (final Object obj : deque) {
                OrderEntry oe = (OrderEntry) obj;
                long effPx = AuctionPriceUtil.effectivePriceFor(oe, sellWire);
                if (effPx <= execPrice) {
                    askOrders.add(oe);
                }
            }
        }

        // Match FIFO across bid/ask order lists
        int bi = 0, ai = 0;
        long bidRem = bi < bidOrders.size() ? bidOrders.get(0).quantity() : 0;
        long askRem = ai < askOrders.size() ? askOrders.get(0).quantity() : 0;

        while (bi < bidOrders.size() && ai < askOrders.size()
            && remaining > 0) {
            long fillQty = Math.min(bidRem, Math.min(askRem, remaining));
            result.addFill(bidOrders.get(bi).orderId(), askOrders.get(ai).orderId(), fillQty);
            remaining -= fillQty;
            bidRem -= fillQty;
            askRem -= fillQty;
            if (bidRem == 0) {
                bi++;
                if (bi < bidOrders.size()) {
                    bidRem = bidOrders.get(bi).quantity();
                }
            }
            if (askRem == 0) {
                ai++;
                if (ai < askOrders.size()) {
                    askRem = askOrders.get(ai).quantity();
                }
            }
        }
    }
}
