/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.DirectBuffer;

/// T-0266 — where a member's processors write their market data (book snapshots and deltas,
/// trades, trading states, system events): the shard's output stream, as [ClusterProtocol#OUT_MD]
/// records, each numbered in the shard's own market-data sequence. As the stream's other records,
/// they are written on every member and published by the leader only, and dropped while the stream
/// is muted (what a member emits outside the log, or a migrating instrument's shadow).
///
/// Thread safety: the service thread only.
@FunctionalInterface
public interface MarketDataOutput {

    /// Writes one market-data record.
    ///
    /// @param body the encoded event (`MatchingEventCodec`'s encoding)
    /// @param offset where it starts
    /// @param length its length; at most `ClusterProtocol.MAX_RECORD_LENGTH - OUT_MD_BODY_OFFSET`
    void write(DirectBuffer body, int offset, int length);
}
