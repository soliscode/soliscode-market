/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("positions are persisted across opens")
    void positionsArePersistedAcrossOpens() {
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
    @DisplayName("a new file starts at zero until initialised")
    void aNewFileStartsAtZeroUntilInitialised() {
        try (SessionJournalPosition positions = SessionJournalPosition.open(dir.resolve("sub/positions"))) {
            assertThat(positions.fresh()).isTrue();
            assertThat(positions.reported()).isZero();
            assertThat(positions.rebuildFrom()).isZero();
        }
    }

    /// T-0617 (ADR 067, section 2): a position forced is read back by the next open.
    @Test
    @DisplayName("a forced position is read back")
    void aForcedPositionIsReadBack() {
        Path file = dir.resolve("forced");
        try (SessionJournalPosition positions = SessionJournalPosition.open(file)) {
            positions.reported(7L);
            positions.force();
            positions.rebuildFrom(9L);
        }
        try (SessionJournalPosition positions = SessionJournalPosition.open(file)) {
            assertThat(positions.reported()).isEqualTo(7L);
            assertThat(positions.rebuildFrom()).isEqualTo(9L);
        }
    }
}
