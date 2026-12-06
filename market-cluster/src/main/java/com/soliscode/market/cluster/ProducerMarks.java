/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.collections.Int2ObjectHashMap;

import com.soliscode.market.matching.SnapshotBuffer;

/// ADR 041 item 4 — for every producer (a session or admin process), the epoch it is in and the
/// highest request number applied in it. Requests are applied one past the mark only: a resend at
/// or below it is a duplicate, one beyond the next is a gap, and a message from any other epoch
/// than the producer's is stale. Part of the replicated, snapshotted state of the service; bounded
/// by the number of producers.
///
/// T-0543 (ADR 056, section 1): the service gives the epoch ([#open]), in log order, so that no
/// epoch of a producer is given twice in a log's history. A request in an epoch that was not
/// given (a producer that never opened one, or a number above the one given) is stale too.
///
/// T-0588 (ADR 060, section 2): each producer also keeps the highest lease token it has been
/// given an epoch under; an open with a lower token is refused ([#open] answers 0). Producers that
/// hold no lease (gateways, admin) send 0 and are never refused.
///
/// Thread safety: the service thread only.
final class ProducerMarks {

    /// The verdict on one request.
    enum Verdict {
        /// Not seen before: apply it.
        NEW,
        /// At or below the mark: a resend.
        DUPLICATE,
        /// Not in the epoch that the producer was last given.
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
        if (mark == null || epoch != mark[0]) {
            return Verdict.STALE_EPOCH;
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

    /// T-0543: gives a producer a new epoch: the higher of its last epoch plus one and the log's
    /// time in seconds. Its request mark starts again at 0. An epoch is at least 1, and each one
    /// given to a producer is higher than every one given to it before, whatever the log's time
    /// does.
    ///
    /// Gives a producer that holds no lease (token 0) a new epoch, as [#open(int, long, long)].
    ///
    /// @param producerId the producer
    /// @param logSeconds the log's time, in seconds since [ClusterProtocol#EPOCH_ORIGIN_SECONDS]
    /// @return the epoch given, or 0 if refused
    int open(final int producerId, final long logSeconds) {
        return open(producerId, logSeconds, 0L);
    }

    /// T-0588: an open whose lease token is lower than the highest the producer was given an epoch
    /// under is refused: nothing changes, and 0 is answered.
    ///
    /// @param producerId the producer
    /// @param logSeconds the log's time, in seconds since [ClusterProtocol#EPOCH_ORIGIN_SECONDS]
    /// @param leaseToken the asker's lease token, 0 for a producer that holds no lease
    /// @return the epoch given, or 0 if refused
    int open(final int producerId, final long logSeconds, final long leaseToken) {
        long[] mark = marks.get(producerId);
        if (mark != null && leaseToken < mark[2]) {
            return 0;
        }
        long last = mark == null ? 0L : mark[0];
        long given = Math.min(Integer.MAX_VALUE, Math.max(last + 1, logSeconds));
        if (given <= last) {
            throw new IllegalStateException("producer " + producerId + " has used every epoch up to " + last);
        }
        if (mark == null) {
            marks.put(producerId, new long[] {given, 0L, leaseToken});
        } else {
            mark[0] = given;
            mark[1] = 0L;
            mark[2] = leaseToken;
        }
        return (int) given;
    }

    /// T-0588 (ADR 060, section 2): whether an open under a lease token is refused: the token is
    /// lower than the one the producer was last given an epoch under.
    ///
    /// @param producerId the producer
    /// @param leaseToken the open's lease token
    /// @return `true` if refused
    boolean refuses(final int producerId, final long leaseToken) {
        long[] mark = marks.get(producerId);
        return mark != null && leaseToken < mark[2];
    }

    /// T-0588: the lease token a producer was last given an epoch under.
    ///
    /// @param producerId the producer
    /// @return the token, 0 if none
    long leaseToken(final int producerId) {
        long[] mark = marks.get(producerId);
        return mark == null ? 0L : mark[2];
    }

    /// Whether a producer can be given another epoch: not once it has the last one that an int holds.
    ///
    /// @param producerId the producer
    /// @return whether [#open] gives an epoch
    boolean canOpen(final int producerId) {
        long[] mark = marks.get(producerId);
        return mark == null || mark[0] < Integer.MAX_VALUE;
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
            out.putInt(producer).putLong(mark[0]).putLong(mark[1]).putLong(mark[2]);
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
            long token = in.getLong(); // T-0588: snapshot version 8
            marks.put(producer, new long[] {epoch, request, token});
        }
    }
}
