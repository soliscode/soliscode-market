/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.matching.BookDeltaBufferPool;

/// The venue's `BookDelta` buffer pool (Feature 026), as Topologies A, B and C make it from the
/// market-data settings: `pool-size` buffers (256 when unset), each with room for
/// `incremental.max-delta-entries` entries, and for the order counts when the `ORDER_COUNT` field
/// group is on. A pool is made when incremental market data is off too; nothing claims from it
/// then.
final class BookDeltaPools {

    /// The pool size when `market.market-data.pool-size` is not set.
    static final int DEFAULT_POOL_SIZE = 256;

    private BookDeltaPools() {
    }

    /// Makes the pool.
    ///
    /// @param md the market-data settings, or `null` for the defaults
    /// @return the pool
    static BookDeltaBufferPool fromSettings(final @Nullable MarketDataProperties md) {
        int poolSize = md != null && md.poolSize() > 0 ? md.poolSize() : DEFAULT_POOL_SIZE;
        MarketDataProperties.Incremental inc = md != null && md.incremental() != null
                ? md.incremental()
                : MarketDataProperties.Incremental.disabled();
        boolean orderCountEnabled = md != null && md.fields() != null
                && md.fields().contains(FieldGroup.ORDER_COUNT);
        return new BookDeltaBufferPool(poolSize, inc.maxDeltaEntries(), orderCountEnabled);
    }
}
