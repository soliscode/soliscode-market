/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;

/// `MatchingEventListener` that applies inbound `BookDelta` / `BookChanged`
/// events to the local `DepthCacheStore` (T-0110 §2 diagram). Registered
/// **first** with the broker so other listeners (e.g.,
/// `MdFixAcceptorBridge`) see fresh cache state on the same callback
/// invocation.
///
/// Single-threaded: instances run on whichever thread is currently driving
/// the broker (MD event pump in primaries — T-0143 / ADR-033; relay-drain
/// on Topology B/C standby).
public final class DepthCacheUpdater implements MatchingEventListener {

    private final DepthCacheStore depthCacheStore;

    /// Creates an updater bound to the given depth-cache store.
    ///
    /// @param depthCacheStoreArg the store to keep current
    public DepthCacheUpdater(final DepthCacheStore depthCacheStoreArg) {
        this.depthCacheStore = depthCacheStoreArg;
    }

    @Override
    public void onBookDelta(final int instrumentId, final BookDelta delta) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry != null) {
            entry.applyDelta(delta);
        }
    }

    @Override
    public void onBookChanged(final int instrumentId, final BookChanged book) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry != null) {
            entry.updateFromBookChanged(book);
        }
    }
}
