/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0290 (ADR 046): a venue snapshot written at the old price scale (versions 1 and 2) is refused,
/// with the way out, rather than restored with every price 10⁵ too small.
@Tag("unit")
class VenueSnapshotVersionTest {

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    @DisplayName("a snapshot at the old scale is refused")
    void aSnapshotAtTheOldScaleIsRefused(final int version) {
        byte[] bytes = SnapshotBuffer.forWriting().putInt(VenueSnapshots.MAGIC).putInt(version).putLong(42L)
                .toByteArray();
        assertThatThrownBy(() -> VenueSnapshots.seqNo(bytes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version " + version + " holds prices at 4 decimals")
                .hasMessageContaining("move or delete the snapshot directory");
    }

    @Test
    @DisplayName("T-0522: a version 3 snapshot, whose book entries have no session, is refused, never misread")
    void aVersion3SnapshotIsRefused() {
        byte[] bytes = SnapshotBuffer.forWriting().putInt(VenueSnapshots.MAGIC).putInt(3).putLong(42L)
                .toByteArray();
        assertThatThrownBy(() -> VenueSnapshots.seqNo(bytes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version 3 has no sessions")
                .hasMessageContaining("move or delete the snapshot directory");
    }

    @Test
    @DisplayName("T-0523: a version 4 snapshot, which has no business date, is refused, never misread")
    void aVersion4SnapshotIsRefused() {
        byte[] bytes = SnapshotBuffer.forWriting().putInt(VenueSnapshots.MAGIC).putInt(4).putLong(42L)
                .toByteArray();
        assertThatThrownBy(() -> VenueSnapshots.seqNo(bytes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version 4 has no business date")
                .hasMessageContaining("move or delete the snapshot, command log and event log directories");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 7})
    @DisplayName("an unknown version is refused")
    void anUnknownVersionIsRefused(final int version) {
        byte[] bytes = SnapshotBuffer.forWriting().putInt(VenueSnapshots.MAGIC).putInt(version).putLong(42L)
                .toByteArray();
        assertThatThrownBy(() -> VenueSnapshots.seqNo(bytes)).hasMessageContaining("Unsupported venue snapshot");
    }

    @Test
    @DisplayName("the current version is read")
    void theCurrentVersionIsRead() {
        byte[] bytes = SnapshotBuffer.forWriting().putInt(VenueSnapshots.MAGIC).putInt(VenueSnapshots.VERSION)
                .putLong(42L)
                .toByteArray();
        assertThat(VenueSnapshots.seqNo(bytes)).isEqualTo(42L);
    }
}
