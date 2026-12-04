/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.zip.CRC32;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.matching.SnapshotBuffer;
import com.soliscode.market.matching.VenueSnapshots;

/// The same venue outside any cluster, applying commands in the order given: what a member's state
/// must equal, in canonical form (its clock-derived values are its own), if the cluster applied
/// every command once and in order.
final class ReferenceVenue {

    private final MatchingVenue venue;
    /// T-0511: the cluster's first command number is the incarnation's. T-0543: the second is the
    /// grant of the producer's epoch; the one producer's commands start at 3.
    private long commandNumber = 2L;

    ReferenceVenue(final MatchingVenue.Factory factory) {
        this.venue = factory.create(new Discard());
        venue.instruments().start();
    }

    void apply(final MatchingCommand command) {
        commandNumber++;
        venue.instruments().dispatch(commandNumber, command);
    }

    long canonicalDigest() {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        MatchingInstruments instruments = venue.instruments();
        VenueSnapshots.write(out, commandNumber, instruments, venue.admin());
        CRC32 crc = new CRC32();
        crc.update(out.toByteArray());
        return crc.getValue();
    }

    /// Drops the venue's events.
    private static final class Discard implements Transport<Object, Object> {
        @Override
        public boolean send(final Object message) {
            return true;
        }

        @Override
        public @Nullable Object poll() {
            return null;
        }

        @Override
        public int drain(final java.util.function.Consumer<Object> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }
}
