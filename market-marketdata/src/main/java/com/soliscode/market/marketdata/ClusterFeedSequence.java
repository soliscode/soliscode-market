/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

/// T-0266 — the matching cluster record a market-data process is delivering: its shard and its
/// market-data number (the shard's own gap-free count of market-data records, the same on every
/// member). The feed sets it before it hands each record's event to the broker, so that what the
/// event is published as can be numbered by it: every market-data process that publishes a shard's
/// line numbers it identically, and a spare that takes a line over continues its numbering.
///
/// Thread safety: the feed thread only (it sets the context, and the broker's listeners read it
/// on the same thread).
public final class ClusterFeedSequence {

    private int shard;
    private long marketDataNumber;

    /// Creates an empty context.
    public ClusterFeedSequence() {
    }

    /// Sets the record being delivered.
    ///
    /// @param shardArg its shard
    /// @param marketDataNumberArg its market-data number
    public void set(final int shardArg, final long marketDataNumberArg) {
        this.shard = shardArg;
        this.marketDataNumber = marketDataNumberArg;
    }

    /// The shard of the record being delivered.
    ///
    /// @return the shard
    public int shard() {
        return shard;
    }

    /// The market-data number of the record being delivered.
    ///
    /// @return the number
    public long marketDataNumber() {
        return marketDataNumber;
    }
}
