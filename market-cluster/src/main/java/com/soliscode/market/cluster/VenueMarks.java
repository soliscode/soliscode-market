/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.matching.SnapshotBuffer;

/// T-0523 (ADR 061, section 1): a shard's **venue marks**, the highest venue command id it has applied
/// for each producer. A venue command whose id is at or below its producer's mark is passed over in log
/// order on every member alike: it changes nothing and writes no record. Id 0 ("no venue id", the admin
/// process's until #594) is never passed over.
///
/// One `long` for each producer, allocated once, so admitting allocates nothing. In the service's
/// snapshot (version 9).
///
/// Thread safety: the service's thread only.
final class VenueMarks {

    private final long[] marks = new long[VenueCommandIds.MAX_PRODUCER + 1];

    /// Admits a command: `true` (and the mark raised) for a venue command whose id is above its
    /// producer's mark, or with id 0, and for every other command.
    ///
    /// @param command the command
    /// @return `false` if it is to be passed over
    boolean admit(final MatchingCommand command) {
        if (!VenueCommandIds.isVenueCommand(command.commandType(), command.instrumentId())) {
            return true;
        }
        long id = command.orderId();
        if (id <= 0L) {
            return true;
        }
        int producer = VenueCommandIds.producer(id);
        if (id <= marks[producer]) {
            return false;
        }
        marks[producer] = id;
        return true;
    }

    /// The mark of a producer.
    ///
    /// @param producer the producer
    /// @return its highest venue command id applied, 0 if none
    long mark(final int producer) {
        return marks[producer];
    }

    /// Writes the marks that are set, in ascending producer order.
    ///
    /// @param out the snapshot buffer
    void write(final SnapshotBuffer out) {
        int count = 0;
        for (final long mark : marks) {
            if (mark != 0L) {
                count++;
            }
        }
        out.putInt(count);
        for (int producer = 0; producer < marks.length; producer++) {
            if (marks[producer] != 0L) {
                out.putInt(producer).putLong(marks[producer]);
            }
        }
    }

    /// Reads marks written by [#write], replacing the current ones.
    ///
    /// @param in the snapshot buffer
    void read(final SnapshotBuffer in) {
        java.util.Arrays.fill(marks, 0L);
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            int producer = in.getInt();
            long mark = in.getLong();
            if (producer < 0 || producer >= marks.length) {
                throw new IllegalStateException("Venue mark of producer " + producer + " out of range");
            }
            marks[producer] = mark;
        }
    }
}
