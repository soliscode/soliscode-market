/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;

/// Adapter the control plane uses to request a current-state snapshot
/// for an instrument when a subscriber subscribes. Implementations adapt
/// the matching layer's depth state into a {@link BookChanged} flyweight
/// or POJO suitable for the plugin's `onBookChanged` callback.
///
/// Phase 1 MVP keeps the interface and its production wiring separate.
/// The interface lives in `market-marketdata.spi` so the control plane
/// + dispatcher can refer to it; the production wiring (which reads
/// from `DepthCacheStore` or similar) is added in Phase 2 along with
/// the periodic-refresh service that needs the same data source.
public interface MdSbeSnapshotProvider {

    /// Returns a current-state snapshot for the given instrument, or
    /// `null` if the instrument is unknown / has no state yet. The
    /// returned reference is valid only until the next call from the
    /// same thread (implementations may reuse flyweights).
    ///
    /// @param instrumentId the matching-layer instrument id
    /// @return snapshot reference, or null if not available
    @Nullable BookChanged bookChangedFor(int instrumentId);
}
