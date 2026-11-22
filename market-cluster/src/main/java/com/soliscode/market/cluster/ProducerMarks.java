/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.collections.Int2ObjectHashMap;

import com.soliscode.market.matching.SnapshotBuffer;

/// ADR 041 item 4 — for every producer (a session or admin process), the epoch it is in and the
/// highest request number applied in it. Requests are applied one past the mark only: a resend at
/// or below it is a duplicate, one beyond the next is a gap, and a message from an older epoch is
/// stale. A new epoch starts at request 1. Part of the replicated, snapshotted state of the
/// service; bounded by the number of producers.
///
/// Thread safety: the service thread only.
final class ProducerMarks {

    /// The verdict on one request.
    enum Verdict {
        /// Not seen before: apply it.
        NEW,
        /// At or below the mark: a resend.
        DUPLICATE,
        /// From an epoch the producer has left.
        STALE_EPOCH,
        /// Skips ahead of the next expected number: an earlier request is missing.
        GAP
    }

    private final Int2ObjectHashMap<long[]> marks = new Int2ObjectHashMap<>();

    /// Checks a request and, if new, records it.
    ///
    /// @param producerId the producer
    /// @param epoch its epoch
    /// @param requestNumber the request's number in that epoch
    /// @return the verdict
    Verdict admit(final int producerId, final int epoch, final long requestNumber) {
        long[] mark = marks.get(producerId);
        if (mark == null) {
            if (requestNumber != 1L) {
                return Verdict.GAP;
            }
            marks.put(producerId, new long[] {epoch, requestNumber});
            return Verdict.NEW;
        }
        if (epoch < mark[0]) {
            return Verdict.STALE_EPOCH;
        }
        if (epoch > mark[0]) {
            if (requestNumber != 1L) {
                return Verdict.GAP;
            }
            mark[0] = epoch;
            mark[1] = requestNumber;
            return Verdict.NEW;
        }
        if (requestNumber <= mark[1]) {
            return Verdict.DUPLICATE;
        }
        if (requestNumber != mark[1] + 1) {
            return Verdict.GAP;
        }
        mark[1] = requestNumber;
        return Verdict.NEW;
    }

    /// The highest request number applied for a producer in its current epoch.
    ///
    /// @param producerId the producer
    /// @return the mark, or 0
    long mark(final int producerId) {
        long[] mark = marks.get(producerId);
        return mark == null ? 0L : mark[1];
    }

    /// The epoch a producer is in.
    ///
    /// @param producerId the producer
    /// @return the epoch, or 0 before its first request
    long epoch(final int producerId) {
        long[] mark = marks.get(producerId);
        return mark == null ? 0L : mark[0];
    }

    /// Writes the marks, in ascending producer order.
    ///
    /// @param out the snapshot buffer
    void write(final SnapshotBuffer out) {
        int[] producers = marks.keySet().stream().mapToInt(Integer::intValue).sorted().toArray();
        out.putInt(producers.length);
        for (final int producer : producers) {
            long[] mark = marks.get(producer);
            out.putInt(producer).putLong(mark[0]).putLong(mark[1]);
        }
    }

    /// Reads marks written by [#write], replacing the current ones.
    ///
    /// @param in the snapshot buffer
    void read(final SnapshotBuffer in) {
        marks.clear();
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            int producer = in.getInt();
            long epoch = in.getLong();
            long request = in.getLong();
            marks.put(producer, new long[] {epoch, request});
        }
    }
}
