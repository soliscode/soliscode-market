/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.transport.codec.sbe.generated.BookDeltaDecoder;

/// Flyweight implementation of `BookDelta` backed by the SBE-generated
/// `BookDeltaDecoder`.
///
/// The SBE repeating-group decoder (`EntriesDecoder`) is a stateful forward
/// iterator — it can only be traversed once per decode and has no indexed
/// access. The `BookDelta` interface requires indexed accessors, so each
/// call to `wrap(decoder)` iterates the group once and copies entry fields
/// into preallocated arrays. The arrays are sized at construction from
/// `maxEntries`, so no heap allocation occurs per decode after the
/// flyweight is constructed.
///
/// Thread safety: NOT thread-safe. One instance per thread (or per-call if
/// the caller copies data out before the next `wrap`).
public final class FlyweightBookDelta implements BookDelta {

    private final int maxEntries;
    private final int[] sides;
    private final int[] updateActions;
    private final long[] prices;
    private final long[] quantities;
    private final int[] orderCounts;

    private int instrumentId;
    private long sequenceNumber;
    private int entryCount;

    /// Creates a flyweight sized for up to `maxEntries` per-level entries.
    /// Must be initialized via `wrap(BookDeltaDecoder)` before any accessor
    /// is called.
    ///
    /// @param maxEntriesArg maximum number of entries this flyweight can hold
    ///        in a single decoded `BookDelta` (typically
    ///        `market.market-data.incremental.max-delta-entries`)
    public FlyweightBookDelta(final int maxEntriesArg) {
        if (maxEntriesArg <= 0) {
            throw new IllegalArgumentException(
                    "maxEntries must be positive: " + maxEntriesArg);
        }
        this.maxEntries = maxEntriesArg;
        this.sides = new int[maxEntriesArg];
        this.updateActions = new int[maxEntriesArg];
        this.prices = new long[maxEntriesArg];
        this.quantities = new long[maxEntriesArg];
        this.orderCounts = new int[maxEntriesArg];
    }

    /// Populates the flyweight from the given decoder. Iterates the
    /// `entries` repeating group exactly once and copies each field into
    /// the internal arrays.
    ///
    /// Entries past `maxEntries` are silently truncated — the caller should
    /// size the flyweight to the deployment's configured delta-entry cap.
    ///
    /// @param decoder the SBE decoder, already positioned on a `BookDelta`
    ///        message (via `decoder.wrap(buffer, offset, blockLength,
    ///        version)`)
    void wrap(final BookDeltaDecoder decoder) {
        this.instrumentId = decoder.instrumentId();
        this.sequenceNumber = decoder.sequenceNumber();
        BookDeltaDecoder.EntriesDecoder entries = decoder.entries();
        int count = Math.min(entries.count(), maxEntries);
        for (int i = 0; i < count; i++) {
            entries.next();
            sides[i] = entries.side();
            updateActions[i] = entries.updateAction();
            prices[i] = entries.price();
            quantities[i] = entries.quantity();
            orderCounts[i] = entries.orderCount();
        }
        this.entryCount = count;
    }

    @Override public long sequenceNumber() { return sequenceNumber; }
    @Override public int instrumentId()    { return instrumentId; }
    @Override public int entryCount()      { return entryCount; }
    @Override public int side(final int entry)          { return sides[entry]; }
    @Override public long price(final int entry)        { return prices[entry]; }
    @Override public long quantity(final int entry)     { return quantities[entry]; }
    @Override public int updateAction(final int entry)  { return updateActions[entry]; }
    @Override public int orderCount(final int entry)    { return orderCounts[entry]; }
}
