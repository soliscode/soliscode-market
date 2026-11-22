/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import net.openhft.chronicle.bytes.Bytes;

/// Decoder for the book-changed log entries written by `BookChangedLogWriter`
/// (`market-matching`, Topology B), stored under `<event-log-path>/book-changed`.
/// The layout is owned by that writer; this class is its read-side copy,
/// used by `market-event-feed-core` (ADR-037).
///
/// Entry layout (raw Chronicle `Bytes`, in order): `instrumentId` (int),
/// `bidCount` (int), `askCount` (int), then `bidCount` × (price long,
/// quantity long), then `askCount` × (price long, quantity long). Levels are
/// best-first.
///
/// The writer drops entries on append failure (derived data), so a reader
/// must treat each entry as a full depth snapshot rather than a delta.
///
/// Thread safety: stateless; safe from any thread.
public final class BookChangedLogCodec {

    /// Upper bound on levels per side accepted from an entry; guards against
    /// decoding a corrupt or foreign entry into an unbounded allocation.
    public static final int MAX_LEVELS_PER_SIDE = 10_000;

    private BookChangedLogCodec() {
    }

    /// Decodes one entry into `into`.
    ///
    /// @param bytes the entry bytes, positioned at the start of the entry
    /// @param into the reusable record to populate
    /// @return `false` if the entry is empty, `true` once decoded
    /// @throws IllegalStateException if the entry declares a negative or
    ///         implausibly large level count
    public static boolean decode(final Bytes<?> bytes, final BookChangedLogRecord into) {
        if (bytes.readRemaining() == 0) {
            return false;
        }
        int instrumentId = bytes.readInt();
        int bidCount = bytes.readInt();
        int askCount = bytes.readInt();
        checkCount(bidCount, "bid");
        checkCount(askCount, "ask");
        into.reset(instrumentId, bidCount, askCount);
        for (int i = 0; i < bidCount; i++) {
            into.bid(i, bytes.readLong(), bytes.readLong());
        }
        for (int i = 0; i < askCount; i++) {
            into.ask(i, bytes.readLong(), bytes.readLong());
        }
        return true;
    }

    private static void checkCount(final int count, final String side) {
        if (count < 0 || count > MAX_LEVELS_PER_SIDE) {
            throw new IllegalStateException("book-changed entry has invalid " + side + " level count " + count);
        }
    }
}
