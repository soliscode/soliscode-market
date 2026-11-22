/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0210 — venue snapshot files: newest valid wins, corrupt files are skipped, old ones pruned.
@Tag("unit")
class VenueSnapshotStoreTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("an empty or missing directory has no snapshot")
    void anEmptyOrMissingDirectoryHasNoSnapshot() {
        assertThat(new VenueSnapshotStore(dir.resolve("none"), 2).latest()).isNull();
        assertThat(new VenueSnapshotStore(dir, 2).latest()).isNull();
    }

    @Test
    @DisplayName("the newest snapshot is returned and only the retained ones are kept")
    void theNewestSnapshotIsReturnedAndOnlyTheRetainedOnesAreKept() throws Exception {
        VenueSnapshotStore store = new VenueSnapshotStore(dir, 2);
        store.write(9L, new byte[] {9});
        store.write(10L, new byte[] {10});
        store.write(100L, new byte[] {100});

        assertThat(store.latest()).containsExactly(100);
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.map(f -> f.getFileName().toString()))
                    .containsExactlyInAnyOrder("venue-00000000000000000010.snap", "venue-00000000000000000100.snap");
        }
    }

    @Test
    @DisplayName("a snapshot failing its crc is skipped")
    void aSnapshotFailingItsCrcIsSkipped() throws Exception {
        VenueSnapshotStore store = new VenueSnapshotStore(dir, 3);
        store.write(1L, new byte[] {1, 1});
        store.write(2L, new byte[] {2, 2});
        Path newest = dir.resolve("venue-00000000000000000002.snap");
        byte[] bytes = Files.readAllBytes(newest);
        bytes[0] ^= 0x7F;
        Files.write(newest, bytes);

        assertThat(store.latest()).containsExactly(1, 1);
    }

    @Test
    @DisplayName("a truncated snapshot is skipped")
    void aTruncatedSnapshotIsSkipped() throws Exception {
        VenueSnapshotStore store = new VenueSnapshotStore(dir, 3);
        store.write(1L, new byte[] {1});
        Files.write(dir.resolve("venue-00000000000000000002.snap"), new byte[] {2});

        assertThat(store.latest()).containsExactly(1);
    }
}
