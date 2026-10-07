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
/// numbers below 2^43), so a correction's id (`fillId ^ Long.MIN_VALUE`) never collides with a fill.
///
/// One allocator is shared by every instrument of a [MatchingInstruments] registry — all on its one
/// matching thread — so fills of different instruments under one command (e.g. uncrossing every
/// instrument's auction) still get distinct ids. Fills outside a sequenced command (a standby's
/// promotion re-submitting triggered stops) continue the last command's count.
///
/// Thread safety: matching thread only.
public final class FillIdAllocator {

    /// Bits reserved for the per-command fill count.
    static final int FILL_BITS = 20;

    private static final Logger LOG = LoggerFactory.getLogger(FillIdAllocator.class);
    private static final long MAX_FILLS_PER_COMMAND = (1L << FILL_BITS) - 1;

    private long base;
    private long count;

    /// Creates an allocator; before the first [#beginCommand] it numbers fills 1, 2, 3, …
    public FillIdAllocator() {
    }

    /// Starts numbering the fills of the command with sequence number `seqNo`.
    ///
    /// @param seqNo the command's sequence number (≥ 0)
    public void beginCommand(final long seqNo) {
        base = seqNo << FILL_BITS;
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
        return fillId >>> FILL_BITS;
    }
}
