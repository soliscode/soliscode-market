package com.soliscode.market.session;

import java.nio.file.Path;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 045 — the session layer's positions in the event journal survive the process, and a new
/// file says it is new, so that it starts at the journal's tail.
@Tag("unit")
class SessionJournalPositionTest {

    @TempDir
    Path dir;

    @Test
    void positions_arePersisted_acrossOpens() {
        Path file = dir.resolve("positions");
        try (SessionJournalPosition positions = SessionJournalPosition.open(file)) {
            assertThat(positions.fresh()).isTrue();
            positions.initialise(3L, 42L);
            positions.reported(43L);
        }
        try (SessionJournalPosition positions = SessionJournalPosition.open(file)) {
            assertThat(positions.fresh()).isFalse();
            assertThat(positions.rebuildFrom()).isEqualTo(3L);
            assertThat(positions.reported()).isEqualTo(43L);
        }
    }

    @Test
    void aNewFile_startsAtZero_untilInitialised() {
        try (SessionJournalPosition positions = SessionJournalPosition.open(dir.resolve("sub/positions"))) {
            assertThat(positions.fresh()).isTrue();
            assertThat(positions.reported()).isZero();
            assertThat(positions.rebuildFrom()).isZero();
        }
    }
}
