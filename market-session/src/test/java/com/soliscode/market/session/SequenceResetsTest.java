/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0237 — the daily sequence resets: once per business date, the participants reset while logged
/// off awaited until they log on, and all of it kept in the file across restarts.
@Tag("unit")
class SequenceResetsTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate TUESDAY = MONDAY.plusDays(1);

    @Test
    @DisplayName("a date is reset once")
    void aDateIsResetOnce() {
        SequenceResets resets = new SequenceResets();
        assertThat(resets.isReset(MONDAY)).isFalse();

        assertThat(resets.reset(MONDAY, List.of("A"))).isTrue();
        assertThat(resets.reset(MONDAY, List.of("B"))).as("the date's second marker").isFalse();
        assertThat(resets.reset(MONDAY.minusDays(3), List.of("B"))).as("an earlier date").isFalse();

        assertThat(resets.isReset(MONDAY)).isTrue();
        assertThat(resets.awaitingFirstLogon("A")).isTrue();
        assertThat(resets.awaitingFirstLogon("B")).isFalse();
        assertThat(resets.lastReset()).isEqualTo(MONDAY);
    }

    @Test
    @DisplayName("a participant is awaited until it logs on")
    void aParticipantIsAwaitedUntilItLogsOn() {
        SequenceResets resets = new SequenceResets();
        resets.reset(MONDAY, List.of("A", "B"));

        resets.loggedOn("A");

        assertThat(resets.awaitingFirstLogon("A")).isFalse();
        assertThat(resets.awaitingFirstLogon("B")).isTrue();
    }

    @Test
    @DisplayName("the state is kept across restarts")
    void theStateIsKeptAcrossRestarts(final @TempDir Path dir) {
        Path file = dir.resolve("sequence-resets");
        SequenceResets before = new SequenceResets(file);
        before.reset(MONDAY, List.of("A", "B"));
        before.loggedOn("B");

        SequenceResets after = new SequenceResets(file);

        assertThat(after.lastReset()).isEqualTo(MONDAY);
        assertThat(after.awaitingFirstLogon("A")).isTrue();
        assertThat(after.awaitingFirstLogon("B")).isFalse();
        assertThat(after.reset(MONDAY, List.of("C"))).as("a marker sent again after the restart").isFalse();
        assertThat(after.reset(TUESDAY, List.of("C"))).isTrue();
        assertThat(new SequenceResets(file).awaitingFirstLogon("C")).isTrue();
    }
}
