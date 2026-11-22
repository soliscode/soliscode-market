/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.collections.Int2ObjectHashMap;

/// Per-instrument last trade price cache with venue segmentation (CLOB vs RFQ). Feature 018.
///
/// Updated by `ExecutionReportBuilder` on fills (the CLOB slot, on the outbound poller's thread) and,
/// T-0307 (Feature 011 Rule MD-3), by the RFQ response poller on RFQ trades (the RFQ slot). Seeded at
/// startup by `ReferencePriceStore`. Read by `PreTradeValidator` for price-band checks, on the order
/// path.
///
/// Thread safety (T-0307): the map is copy-on-write: readers read the published map without a lock,
/// never changed once published; a writer that misses (an instrument's first price) copies it under
/// the cache's lock. An entry's fields are `volatile`; each price is written by one thread, the last
/// source by whichever wrote last.
public final class LastTradePriceCache {

    private volatile Int2ObjectHashMap<LastTradeEntry> cache;

    /// Creates a cache with the given initial map capacity.
    ///
    /// @param initialCapacity initial capacity for the underlying map
    public LastTradePriceCache(final int initialCapacity) {
        this.cache = new Int2ObjectHashMap<>(initialCapacity, 0.6f);
    }

    private LastTradeEntry entryFor(final int instrumentId) {
        LastTradeEntry entry = cache.get(instrumentId);
        if (entry != null) {
            return entry;
        }
        synchronized (this) {
            Int2ObjectHashMap<LastTradeEntry> current = cache;
            entry = current.get(instrumentId);
            if (entry == null) {
                entry = new LastTradeEntry();
                Int2ObjectHashMap<LastTradeEntry> copy = new Int2ObjectHashMap<>(current);
                copy.put(instrumentId, entry);
                cache = copy;
            }
            return entry;
        }
    }

    /// Returns the last trade entry for the given instrument, or `null` if not cached.
    ///
    /// @param instrumentId the instrument to look up
    /// @return the cached entry, or `null`
    public LastTradeEntry get(final int instrumentId) {
        return cache.get(instrumentId);
    }

    /// Updates the CLOB last trade price for the given instrument.
    ///
    /// @param instrumentId the instrument to update
    /// @param price the new CLOB last trade price (`PriceScale`, ×10⁹)
    public void updateClob(final int instrumentId, final long price) {
        LastTradeEntry entry = entryFor(instrumentId);
        entry.clobLastPx = price;
        entry.lastUpdateSource = 0;
    }

    /// Updates the RFQ last trade price for the given instrument.
    ///
    /// @param instrumentId the instrument to update
    /// @param price the new RFQ last trade price (`PriceScale`, ×10⁹)
    public void updateRfq(final int instrumentId, final long price) {
        LastTradeEntry entry = entryFor(instrumentId);
        entry.rfqLastPx = price;
        entry.lastUpdateSource = 1;
    }

    /// Returns the last trade price for the given instrument (CLOB preferred), or 0.
    ///
    /// @param instrumentId the instrument to look up
    /// @return the last trade price (`PriceScale`, ×10⁹), or `0`
    public long getLastPrice(final int instrumentId) {
        LastTradeEntry entry = cache.get(instrumentId);
        if (entry == null) {
            return 0L;
        }
        return entry.clobLastPx != 0 ? entry.clobLastPx : entry.rfqLastPx;
    }

    /// Seeds this cache from an external reference. Used by `ReferencePriceStore` on startup.
    ///
    /// @param instrumentId the instrument to seed
    /// @param clobPrice the CLOB last trade price (`PriceScale`, ×10⁹)
    /// @param rfqPrice the RFQ last trade price (`PriceScale`, ×10⁹)
    public void seed(final int instrumentId, final long clobPrice, final long rfqPrice) {
        LastTradeEntry entry = entryFor(instrumentId);
        entry.clobLastPx = clobPrice;
        entry.rfqLastPx = rfqPrice;
    }

    /// Returns the last trade price for use in price-band checks. Returns the most recently
    /// updated slot (CLOB or RFQ), or 0 if no price is available.
    ///
    /// @param instrumentId the instrument to look up
    /// @return the reference price (`PriceScale`, ×10⁹), or `0`
    public long getForPriceBand(final int instrumentId) {
        LastTradeEntry entry = cache.get(instrumentId);
        if (entry == null) {
            return 0L;
        }
        // Return whichever slot was updated most recently
        if (entry.lastUpdateSource == 1) {
            return entry.rfqLastPx != 0 ? entry.rfqLastPx : entry.clobLastPx;
        }
        return entry.clobLastPx != 0 ? entry.clobLastPx : entry.rfqLastPx;
    }

    /// Returns the CLOB last trade price (used for stop-trigger reference), or 0 if not set.
    ///
    /// @param instrumentId the instrument to look up
    /// @return the CLOB last trade price (`PriceScale`, ×10⁹), or `0`
    public long getForStopTrigger(final int instrumentId) {
        LastTradeEntry entry = cache.get(instrumentId);
        return entry != null ? entry.clobLastPx : 0L;
    }

    /// Returns the number of instruments in the cache.
    ///
    /// @return the cache size
    public int size() {
        return cache.size();
    }

    /// Entry holding two venue-segmented price slots per instrument.
    public static final class LastTradeEntry {
        // last CLOB fill price; 0 if no CLOB trade today
        private volatile long clobLastPx;
        // last RFQ fill price; 0 if no RFQ trade today
        private volatile long rfqLastPx;
        // 0=CLOB, 1=RFQ
        private volatile int lastUpdateSource;

        /// Creates a zero-initialized entry.
        public LastTradeEntry() {}

        /// Returns the CLOB last trade price.
        ///
        /// @return the CLOB price, or `0`
        public long clobLastPx() { return clobLastPx; }

        /// Returns the RFQ last trade price.
        ///
        /// @return the RFQ price, or `0`
        public long rfqLastPx() { return rfqLastPx; }

        /// Returns the last update source (0=CLOB, 1=RFQ).
        ///
        /// @return the source identifier
        public int lastUpdateSource() { return lastUpdateSource; }
    }
}
