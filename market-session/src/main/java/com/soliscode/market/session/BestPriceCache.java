package com.soliscode.market.session;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.PegType;

/// Per-instrument best bid/ask cache. Updated from PriceReference events (eventType=3).
///
/// Used by `PreTradeValidator` for price-band pre-trade checks and by
/// `CinbBestPriceMonitor` (T-0046) to cancel resting CINB orders that
/// fall off the best.
///
/// Thread safety: NOT thread-safe. Accessed from the session thread only (T1).
public final class BestPriceCache {

    /// Listener for best-price changes. Fired by [#update] whenever the
    /// stored bid or ask for an instrument differs from the new value.
    /// Same-thread invocation — runs synchronously from the caller of
    /// `update`. T-0046.
    @FunctionalInterface
    public interface BestPriceChangeListener {
        /// Invoked once per actual change to either best bid or best ask.
        /// `newBestBid` / `newBestAsk` are the values that have just
        /// been written to the cache.
        ///
        /// @param instrumentId the instrument whose best changed
        /// @param newBestBid the new best bid (fixed-point x 10,000; `0` if no bids)
        /// @param newBestAsk the new best ask (fixed-point x 10,000; `0` if no asks)
        void onBestPriceChange(int instrumentId, long newBestBid, long newBestAsk);
    }

    private final Int2ObjectHashMap<BestPrices> cache;

    /// `null` = no subscriber. Set once at wiring time by
    /// `SessionConfiguration` (T-0046).
    private @Nullable BestPriceChangeListener listener;

    /// Creates a cache with the given initial map capacity.
    ///
    /// @param initialCapacity initial capacity for the underlying map
    public BestPriceCache(final int initialCapacity) {
        this.cache = new Int2ObjectHashMap<>(initialCapacity, 0.6f);
    }

    /// Registers (or clears) the best-price change listener. Replaces
    /// any previous listener — only one subscriber is supported. The
    /// production wiring registers a `CinbBestPriceMonitor` here.
    ///
    /// @param listenerArg the listener to call on changes, or `null` to clear
    public void setListener(final @Nullable BestPriceChangeListener listenerArg) {
        this.listener = listenerArg;
    }

    /// Updates best bid/ask for the given instrument. Called on PriceReference events.
    ///
    /// Fires the registered [BestPriceChangeListener] synchronously when
    /// either price differs from the cached value. A redundant update
    /// (same bid AND same ask) is a no-op for the listener. Pre-T-0046
    /// behaviour with no listener wired is preserved.
    ///
    /// @param instrumentId the instrument to update
    /// @param bestBid the new best bid price (fixed-point x 10,000)
    /// @param bestAsk the new best ask price (fixed-point x 10,000)
    public void update(final int instrumentId, final long bestBid, final long bestAsk) {
        BestPrices entry = cache.computeIfAbsent(instrumentId, k -> new BestPrices());
        boolean changed = entry.bestBidPx != bestBid || entry.bestAskPx != bestAsk;
        entry.bestBidPx = bestBid;
        entry.bestAskPx = bestAsk;
        if (changed && listener != null) {
            listener.onBestPriceChange(instrumentId, bestBid, bestAsk);
        }
    }

    /// Returns the best prices for the given instrument, or `null` if not cached.
    ///
    /// @param instrumentId the instrument to look up
    /// @return the cached best prices, or `null`
    public BestPrices get(final int instrumentId) {
        return cache.get(instrumentId);
    }

    /// Returns the best bid price for the given instrument, or 0 if not cached.
    ///
    /// @param instrumentId the instrument to look up
    /// @return the best bid price (fixed-point x 10,000), or `0`
    public long getBestBid(final int instrumentId) {
        BestPrices entry = cache.get(instrumentId);
        return entry != null ? entry.bestBidPx : 0L;
    }

    /// Returns the best ask price for the given instrument, or 0 if not cached.
    ///
    /// @param instrumentId the instrument to look up
    /// @return the best ask price (fixed-point x 10,000), or `0`
    public long getBestAsk(final int instrumentId) {
        BestPrices entry = cache.get(instrumentId);
        return entry != null ? entry.bestAskPx : 0L;
    }

    /// Returns `true` if the reference price required by the given peg type is currently available.
    ///
    /// BID_PEG requires bestBid > 0. ASK_PEG requires bestAsk > 0. MID_PEG requires both > 0.
    /// MARKET_PEG (buy side) uses bestAsk; sell side uses bestBid. NONE always returns false.
    ///
    /// @param pegType the peg type wire value
    /// @param side the domain side (0=Buy, 1=Sell)
    /// @param instrumentId the instrument to query
    /// @return true if the required reference price is available
    public boolean isPriceAvailable(final byte pegType, final int side, final int instrumentId) {
        BestPrices prices = cache.get(instrumentId);
        if (prices == null) {
            return false;
        }
        return switch (PegType.fromWire(pegType)) {
            case BID_PEG    -> prices.bestBidPx > 0;
            case ASK_PEG    -> prices.bestAskPx > 0;
            case MID_PEG    -> prices.bestBidPx > 0 && prices.bestAskPx > 0;
            case MARKET_PEG -> side == 0 ? prices.bestAskPx > 0 : prices.bestBidPx > 0;
            default         -> false;
        };
    }

    /// Returns the number of instruments in the cache.
    ///
    /// @return the cache size
    public int size() {
        return cache.size();
    }

    /// Mutable holder for best bid and ask prices of a single instrument.
    public static final class BestPrices {
        // fixed-point x 10,000; 0 if no bids
        private long bestBidPx;
        // fixed-point x 10,000; 0 if no asks
        private long bestAskPx;

        /// Creates a zero-initialized best prices holder.
        public BestPrices() {}

        /// Returns the best bid price (fixed-point x 10,000).
        ///
        /// @return the best bid, or `0` if no bids
        public long bestBidPx() { return bestBidPx; }

        /// Returns the best ask price (fixed-point x 10,000).
        ///
        /// @return the best ask, or `0` if no asks
        public long bestAskPx() { return bestAskPx; }
    }
}
