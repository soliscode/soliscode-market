/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class BookSnapshotProviderTest {

    @Test
    @DisplayName("snapshot rejects non positive instrument id")
    void snapshotRejectsNonPositiveInstrumentId() {
        assertThatThrownBy(() -> new BookSnapshotProvider.Snapshot(0, 0L, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("instrumentId must be positive");
    }

    @Test
    @DisplayName("snapshot rejects negative seq num")
    void snapshotRejectsNegativeSeqNum() {
        assertThatThrownBy(() -> new BookSnapshotProvider.Snapshot(1, -1L, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("snapshotSeqNum must be non-negative");
    }

    @Test
    @DisplayName("snapshot rejects null body")
    void snapshotRejectsNullBody() {
        assertThatThrownBy(() -> new BookSnapshotProvider.Snapshot(1, 0L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("body required");
    }

    @Test
    @DisplayName("snapshot valid fields including zero seq and empty body succeed")
    void snapshotValidFieldsIncludingZeroSeqAndEmptyBodySucceed() {
        byte[] body = {1, 2, 3};
        BookSnapshotProvider.Snapshot s = new BookSnapshotProvider.Snapshot(7, 0L, body);
        assertThat(s.instrumentId()).isEqualTo(7);
        assertThat(s.snapshotSeqNum()).isZero();
        assertThat(s.body()).containsExactly(1, 2, 3);
    }
}
