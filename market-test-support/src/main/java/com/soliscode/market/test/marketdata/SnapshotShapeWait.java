/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixFields;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

/// Waits for a market-data snapshot of a given shape (so many bid and ask levels), for the
/// market-data test clients. After the first snapshot of that shape it waits a further quiet
/// window ([#QUIET_MILLIS]) and returns the last one of that shape, so a later snapshot can
/// replace a stale one.
final class SnapshotShapeWait {

    /// How long to wait for a later snapshot once one of the shape has arrived.
    static final long QUIET_MILLIS = 20L;

    private static final int SHAPES_LIMIT = 400;

    private SnapshotShapeWait() {
    }

    /// The snapshot from `queue` with `bidLevels` bids and `askLevels` asks.
    ///
    /// @param queue the symbol's snapshots
    /// @param symbol the symbol, for the failure message
    /// @param bidLevels the bid levels wanted
    /// @param askLevels the ask levels wanted
    /// @param timeout how long to wait
    /// @return the last snapshot of that shape before the queue went quiet
    /// @throws AssertionError if none of that shape arrives in time; its message lists the shapes
    ///         seen
    static FixView await(final BlockingQueue<FixView> queue, final String symbol, final int bidLevels,
            final int askLevels, final Duration timeout) {
        long start = System.currentTimeMillis();
        long deadline = start + timeout.toMillis();
        Observed observed = new Observed(start);
        FixView lastMatch = null;
        long remaining = deadline - System.currentTimeMillis();
        while (remaining > 0) {
            FixView msg = poll(queue, lastMatch != null ? Math.min(remaining, QUIET_MILLIS) : remaining);
            if (msg == null && (lastMatch != null || Thread.currentThread().isInterrupted())) {
                break;
            }
            if (msg != null && observed.add(msg, bidLevels, askLevels)) {
                lastMatch = msg;
            }
            remaining = deadline - System.currentTimeMillis();
        }
        if (lastMatch != null) {
            return lastMatch;
        }
        throw new AssertionError("No snapshot with " + bidLevels + " bids and " + askLevels + " asks for symbol="
                + symbol + " within " + timeout + " [T-0139 diag: " + observed.describe() + "]");
    }

    /// Counts the `NoMDEntries` entries whose `MDEntryType (269)` is `type` ('0' bid, '1' ask).
    ///
    /// @param view the snapshot
    /// @param type the entry type
    /// @return how many; for a message not captured as bytes, 1 if its (last) entry type matches
    static int countEntries(final FixView view, final char type) {
        if (view instanceof ArtioFixView artio) {
            int[] count = new int[1];
            FixFields.forEach(artio.bytes(), (tag, bytes, offset, length) -> {
                if (tag == FixTags.MD_ENTRY_TYPE && length > 0 && bytes[offset] == type) {
                    count[0]++;
                }
            });
            return count[0];
        }
        return view.isSetField(FixTags.MD_ENTRY_TYPE) && view.getChar(FixTags.MD_ENTRY_TYPE) == type ? 1 : 0;
    }

    private static @Nullable FixView poll(final BlockingQueue<FixView> queue, final long millis) {
        try {
            return queue.poll(millis, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /// The snapshots seen while waiting, for the failure message (T-0139): none delivered tells a
    /// starved pipeline from a book of the wrong shape.
    private static final class Observed {
        private final long start;
        private final StringBuilder shapes = new StringBuilder();
        private int count;
        private long firstSeenMs = -1L;
        private long lastSeenMs = -1L;

        Observed(final long startArg) {
            this.start = startArg;
        }

        /// Records a snapshot.
        ///
        /// @return whether it has the shape wanted
        boolean add(final FixView msg, final int bidLevels, final int askLevels) {
            int bids = countEntries(msg, '0');
            int asks = countEntries(msg, '1');
            long sinceStart = System.currentTimeMillis() - start;
            count++;
            if (firstSeenMs < 0L) {
                firstSeenMs = sinceStart;
            }
            lastSeenMs = sinceStart;
            if (shapes.length() < SHAPES_LIMIT) {
                shapes.append(bids).append('/').append(asks).append('@').append(sinceStart).append("ms ");
            }
            return bids == bidLevels && asks == askLevels;
        }

        String describe() {
            if (count == 0) {
                return "observed=0 snapshots (NONE delivered — MD pipeline starved or not subscribed)";
            }
            return "observed=" + count + " snapshots firstSeen=" + firstSeenMs + "ms lastSeen=" + lastSeenMs
                    + "ms shapes(bids/asks@ms)=[" + shapes.toString().trim() + "]";
        }
    }
}
