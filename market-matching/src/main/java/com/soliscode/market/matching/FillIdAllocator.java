/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0209: assigns fill ids that are unique across the venue's instruments and stable across
/// restarts.
///
/// A fill id is `(commandSeqNo << 20) | n`, where `commandSeqNo` is the sequence number of the
/// command being applied (from the command log, so venue-wide and monotonic across restarts) and
/// `n` counts the fills that command produced, from 1. Replaying the command log therefore
/// regenerates the same ids, and no snapshot state is needed. The sign bit stays clear (sequence
/// numbers below 2^39, see the shard bits below), so a correction's id (`fillId ^ Long.MIN_VALUE`)
/// never collides with a fill.
///
/// One allocator is shared by every instrument of a [MatchingInstruments] registry — all on its one
/// matching thread — so fills of different instruments under one command (e.g. uncrossing every
/// instrument's auction) still get distinct ids. Fills outside a sequenced command (a standby's
/// promotion re-submitting triggered stops) continue the last command's count.
///
/// ADR 041 (T-0092): with more than one shard, each its own matching cluster numbering its own
/// commands, a fill id also carries the shard: `(shard << 59) | (commandSeqNo << 20) | n`, the
/// shard in [#SHARD_BITS] bits below the sign bit and the sequence number below `2^39`. Shard 0's ids
/// are those above, so a single-shard venue's ids are unchanged; an instrument that moves to another
/// shard gets that shard's ids, which never meet the old shard's.
///
/// Thread safety: matching thread only.
public final class FillIdAllocator {

    /// Bits reserved for the per-command fill count.
    static final int FILL_BITS = 20;
    /// Bits for the shard id, below the sign bit.
    static final int SHARD_BITS = 4;
    /// The highest shard id of matching's: 14. ADR 048 (T-0306): the shard bits' last value, 15, is
    /// RFQ's, whose trade ids take the same form, so no matching fill id can equal one.
    public static final int MAX_SHARD = (1 << SHARD_BITS) - 2;
    /// ADR 048: the shard number of RFQ's trade ids.
    public static final int RFQ_SHARD = (1 << SHARD_BITS) - 1;
    private static final int SHARD_SHIFT = 63 - SHARD_BITS;
    private static final long SEQ_MASK = (1L << (SHARD_SHIFT - FILL_BITS)) - 1;

    private static final Logger LOG = LoggerFactory.getLogger(FillIdAllocator.class);
    private static final long MAX_FILLS_PER_COMMAND = (1L << FILL_BITS) - 1;

    private long shardBits;
    private long base;
    private long count;

    /// Creates an allocator; before the first [#beginCommand] it numbers fills 1, 2, 3, …
    public FillIdAllocator() {
    }

    /// Sets the shard whose fills this allocator numbers.
    ///
    /// @param shard the shard id, 0 to [#MAX_SHARD]
    /// @throws IllegalArgumentException if out of range
    public void shard(final int shard) {
        if (shard < 0 || shard > MAX_SHARD) {
            throw new IllegalArgumentException("shard must be 0.." + MAX_SHARD + ": " + shard);
        }
        shardBits = (long) shard << SHARD_SHIFT;
    }

    /// Starts numbering the fills of the command with sequence number `seqNo`.
    ///
    /// @param seqNo the command's sequence number (≥ 0)
    public void beginCommand(final long seqNo) {
        base = shardBits | ((seqNo & SEQ_MASK) << FILL_BITS);
        count = 0L;
    }

    /// Returns the next fill id.
    ///
    /// @return a fill id, unique for this venue
    public long next() {
        if (count == MAX_FILLS_PER_COMMAND) {
            LOG.error("Fill-id space of one command exhausted ({} fills); ids may repeat", MAX_FILLS_PER_COMMAND);
        }
        return base | (++count & MAX_FILLS_PER_COMMAND);
    }

    /// Returns the sequence number of the command a fill id belongs to.
    ///
    /// @param fillId a fill id from [#next]
    /// @return the command's sequence number
    public static long commandSeqNo(final long fillId) {
        return (fillId >>> FILL_BITS) & SEQ_MASK;
    }

    /// Returns the shard a fill id belongs to.
    ///
    /// @param fillId a fill id from [#next]
    /// @return the shard id
    public static int shardOf(final long fillId) {
        return (int) ((fillId >>> SHARD_SHIFT) & RFQ_SHARD);
    }
}
