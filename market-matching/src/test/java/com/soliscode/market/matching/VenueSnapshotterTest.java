/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0210 — the snapshotter writes a venue snapshot when one is due and commands have moved on.
@Tag("unit")
class VenueSnapshotterTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("a snapshot is taken only when due and only when commands were applied")
    void aSnapshotIsTakenOnlyWhenDueAndOnlyWhenCommandsWereApplied() {
        MatchingInstruments instruments = MatchingInstruments.of();
        VenueSnapshotStore store = new VenueSnapshotStore(dir, 2);
        try (VenueSnapshotter snapshotter = new VenueSnapshotter(instruments, null, store, 3600)) {
            instruments.restoredTo(5L);
            assertThat(snapshotter.maybeSnapshot()).as("interval not elapsed").isFalse();

            snapshotter.snapshotNow();
            awaitSnapshot(store, 5L);
            assertThat(snapshotter.maybeSnapshot()).as("no new commands").isFalse();
        }
    }

    @Test
    @DisplayName("the written snapshot restores the sequence number")
    void theWrittenSnapshotRestoresTheSequenceNumber() {
        MatchingInstruments instruments = MatchingInstruments.of();
        instruments.restoredTo(42L);
        VenueSnapshotStore store = new VenueSnapshotStore(dir, 2);
        try (VenueSnapshotter snapshotter = new VenueSnapshotter(instruments, null, store, 1)) {
            snapshotter.snapshotNow();
        }
        byte[] snapshot = store.latest();
        assertThat(snapshot).isNotNull();

        MatchingInstruments restored = MatchingInstruments.of();
        assertThat(VenueSnapshots.restore(snapshot, restored, null)).isEqualTo(42L);
        assertThat(restored.lastSequence()).isEqualTo(42L);
    }

    private static void awaitSnapshot(final VenueSnapshotStore store, final long seqNo) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (store.latest() == null || VenueSnapshots.seqNo(store.latest()) != seqNo) {
            assertThat(System.nanoTime()).as("snapshot written").isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }
}
