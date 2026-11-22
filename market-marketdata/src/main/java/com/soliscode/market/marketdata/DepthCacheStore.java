/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.collections.Object2IntHashMap;

/// Container for all per-instrument DepthCacheEntry instances.
///
/// Backed by Agrona `Int2ObjectHashMap` for O(1) lookup
/// without boxing. Initialised at startup with one entry per
/// configured instrument.
///
/// Thread safety: the entries' contents are written only by the single MD event pump thread
/// (relay-drain thread on B/C standby). The entries and the symbol index are filled by
/// [#register] while the store is built, before any thread that reads them starts, and not
/// changed afterwards; the index is a plain map, so registering an instrument at runtime would
/// need a safe publication first.
public class DepthCacheStore {

    private static final int NO_INSTRUMENT = -1;

    private final Int2ObjectHashMap<DepthCacheEntry> entries;
    /// T-0341: each registered entry's symbol, to its instrument id.
    private final Object2IntHashMap<String> idsBySymbol;

    /// Creates a store pre-sized for the given number of instruments.
    ///
    /// @param instrumentCount expected number of instruments
    public DepthCacheStore(final int instrumentCount) {
        this.entries = new Int2ObjectHashMap<>(instrumentCount, 0.65f);
        this.idsBySymbol = new Object2IntHashMap<>(instrumentCount, 0.65f, NO_INSTRUMENT);
    }

    /// Registers a depth cache entry for the given instrument.
    ///
    /// @param instrumentId the instrument identity
    /// @param entry the pre-allocated depth cache entry
    public void register(final int instrumentId, final DepthCacheEntry entry) {
        DepthCacheEntry previous = entries.put(instrumentId, entry);
        if (previous != null && idsBySymbol.getValue(previous.symbol()) == instrumentId) {
            idsBySymbol.removeKey(previous.symbol());
        }
        idsBySymbol.put(entry.symbol(), instrumentId);
    }

    /// T-0341: the instrument whose entry has `symbol`, whatever its id.
    ///
    /// @param symbol the symbol
    /// @return the instrument id, or `-1` if no entry has that symbol
    public int instrumentIdOf(final String symbol) {
        return idsBySymbol.getValue(symbol);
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
        for (final DepthCacheEntry entry : entries.values()) {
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
