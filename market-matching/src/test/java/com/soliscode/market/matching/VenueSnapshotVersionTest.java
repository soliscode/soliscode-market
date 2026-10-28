package com.soliscode.market.matching;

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
    void aSnapshotAtTheOldScale_isRefused(final int version) {
        byte[] bytes = SnapshotBuffer.forWriting().putInt(VenueSnapshots.MAGIC).putInt(version).putLong(42L)
                .toByteArray();
        assertThatThrownBy(() -> VenueSnapshots.seqNo(bytes))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version " + version + " holds prices at 4 decimals")
                .hasMessageContaining("move or delete the snapshot directory");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 4})
    void anUnknownVersion_isRefused(final int version) {
        byte[] bytes = SnapshotBuffer.forWriting().putInt(VenueSnapshots.MAGIC).putInt(version).putLong(42L)
                .toByteArray();
        assertThatThrownBy(() -> VenueSnapshots.seqNo(bytes)).hasMessageContaining("Unsupported venue snapshot");
    }

    @Test
    void theCurrentVersion_isRead() {
        byte[] bytes = SnapshotBuffer.forWriting().putInt(VenueSnapshots.MAGIC).putInt(VenueSnapshots.VERSION)
                .putLong(42L)
                .toByteArray();
        assertThat(VenueSnapshots.seqNo(bytes)).isEqualTo(42L);
    }
}
