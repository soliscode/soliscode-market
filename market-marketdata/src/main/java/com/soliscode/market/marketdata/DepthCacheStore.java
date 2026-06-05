package com.soliscode.market.marketdata;

import org.agrona.collections.Int2ObjectHashMap;

/// Container for all per-instrument DepthCacheEntry instances.
///
/// Backed by Agrona `Int2ObjectHashMap` for O(1) lookup
/// without boxing. Initialised at startup with one entry per
/// configured instrument.
///
/// Thread safety: written only by the single MD event pump thread
/// (relay-drain thread on B/C standby).
public class DepthCacheStore {

    private final Int2ObjectHashMap<DepthCacheEntry> entries;

    /// Creates a store pre-sized for the given number of instruments.
    ///
    /// @param instrumentCount expected number of instruments
    public DepthCacheStore(final int instrumentCount) {
        this.entries = new Int2ObjectHashMap<>(instrumentCount, 0.65f);
    }

    /// Registers a depth cache entry for the given instrument.
    ///
    /// @param instrumentId the instrument identity
    /// @param entry the pre-allocated depth cache entry
    public void register(final int instrumentId, final DepthCacheEntry entry) {
        entries.put(instrumentId, entry);
    }

    /// Returns the depth cache entry for the given instrument, or null.
    ///
    /// @param instrumentId the instrument identity
    /// @return the entry, or null if not registered
    public DepthCacheEntry get(final int instrumentId) {
        return entries.get(instrumentId);
    }

    /// Clears all depth entries. Used by test reset for isolation between tests.
    public void reset() {
        for (DepthCacheEntry entry : entries.values()) {
            entry.clear();
        }
    }

    /// Returns a fresh `int[]` snapshot of the registered instrument ids
    /// (T-0099 N5). Used by `SnapshotRefresher` at startup to capture the
    /// instrument list to iterate.
    ///
    /// Allocates per call; not intended for the hot path. The returned
    /// array's order is unspecified (driven by the backing Agrona
    /// `Int2ObjectHashMap`'s probe sequence).
    ///
    /// Thread safety: the backing map's invariant is "writer on the
    /// MD event pump thread only" (set up at boot via `register`),
    /// so this method should be called after registration is complete and
    /// before runtime mutation — typically at Spring `@PostConstruct`
    /// time on the snapshot-refresh path.
    ///
    /// @return new array containing the registered instrument ids
    public int[] instrumentIds() {
        int[] ids = new int[entries.size()];
        int[] idx = {0};
        entries.forEachInt((id, entry) -> ids[idx[0]++] = id);
        return ids;
    }
}
