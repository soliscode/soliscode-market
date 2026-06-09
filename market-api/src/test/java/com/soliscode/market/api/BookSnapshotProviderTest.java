package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class BookSnapshotProviderTest {

    @Test
    void snapshot_rejectsNonPositiveInstrumentId() {
        assertThatThrownBy(() -> new BookSnapshotProvider.Snapshot(0, 0L, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("instrumentId must be positive");
    }

    @Test
    void snapshot_rejectsNegativeSeqNum() {
        assertThatThrownBy(() -> new BookSnapshotProvider.Snapshot(1, -1L, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("snapshotSeqNum must be non-negative");
    }

    @Test
    void snapshot_rejectsNullBody() {
        assertThatThrownBy(() -> new BookSnapshotProvider.Snapshot(1, 0L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("body required");
    }

    @Test
    void snapshot_validFields_includingZeroSeqAndEmptyBody_succeed() {
        byte[] body = {1, 2, 3};
        BookSnapshotProvider.Snapshot s = new BookSnapshotProvider.Snapshot(7, 0L, body);
        assertThat(s.instrumentId()).isEqualTo(7);
        assertThat(s.snapshotSeqNum()).isZero();
        assertThat(s.body()).containsExactly(1, 2, 3);
    }
}
