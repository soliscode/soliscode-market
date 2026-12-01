/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0237 — the daily sequence resets: once per business date, the participants reset while logged
/// off awaited until they log on, and all of it kept in the file across restarts.
@Tag("unit")
class SequenceResetsTest {

    private static final String FIX44 = "FIX.4.4";
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate TUESDAY = MONDAY.plusDays(1);

    @Test
    @DisplayName("a date is reset once")
    void aDateIsResetOnce() {
        SequenceResets resets = new SequenceResets();
        assertThat(resets.isReset(MONDAY)).isFalse();

        assertThat(resets.reset(MONDAY, awaited("A"))).isTrue();
        assertThat(resets.reset(MONDAY, awaited("B"))).as("the date's second marker").isFalse();
        assertThat(resets.reset(MONDAY.minusDays(3), awaited("B"))).as("an earlier date").isFalse();

        assertThat(resets.isReset(MONDAY)).isTrue();
        assertThat(resets.awaitingFirstLogon("A", FIX44)).isTrue();
        assertThat(resets.awaitingFirstLogon("B", FIX44)).isFalse();
        assertThat(resets.lastReset()).isEqualTo(MONDAY);
    }

    @Test
    @DisplayName("a participant is awaited until it logs on")
    void aParticipantIsAwaitedUntilItLogsOn() {
        SequenceResets resets = new SequenceResets();
        resets.reset(MONDAY, awaited("A", "B"));

        resets.loggedOn("A", FIX44);

        assertThat(resets.awaitingFirstLogon("A", FIX44)).isFalse();
        assertThat(resets.awaitingFirstLogon("B", FIX44)).isTrue();
    }

    @Test
    @DisplayName("the state is kept across restarts")
    void theStateIsKeptAcrossRestarts(final @TempDir Path dir) {
        Path file = dir.resolve("sequence-resets");
        SequenceResets before = new SequenceResets(file);
        before.reset(MONDAY, awaited("A", "B"));
        before.loggedOn("B", FIX44);

        SequenceResets after = new SequenceResets(file);

        assertThat(after.lastReset()).isEqualTo(MONDAY);
        assertThat(after.awaitingFirstLogon("A", FIX44)).isTrue();
        assertThat(after.awaitingFirstLogon("B", FIX44)).isFalse();
        assertThat(after.reset(MONDAY, awaited("C"))).as("a marker sent again after the restart").isFalse();
        assertThat(after.reset(TUESDAY, awaited("C"))).isTrue();
        assertThat(new SequenceResets(file).awaitingFirstLogon("C", FIX44)).isTrue();
    }

    @Test
    @DisplayName("T-0182: each version is awaited on its own, and a Logon in one leaves the other, across a restart")
    void eachVersionIsAwaitedOnItsOwn(final @TempDir Path dir) throws IOException {
        Path file = dir.resolve("sequence-resets");
        SequenceResets before = new SequenceResets(file);
        before.reset(MONDAY, List.of(new SequenceResets.Awaited("A", FIX44),
                new SequenceResets.Awaited("A", "FIXT.1.1"), new SequenceResets.Awaited("B C ", "FIXT.1.1")));
        before.loggedOn("A", FIX44);
        before.loggedOn("B C ", FIX44);

        SequenceResets after = new SequenceResets(file);

        assertThat(after.awaitingFirstLogon("A", FIX44)).isFalse();
        assertThat(after.awaitingFirstLogon("A", "FIXT.1.1")).isTrue();
        assertThat(after.awaitingFirstLogon("B C ", "FIXT.1.1")).as("a CompID with spaces").isTrue();
        assertThat(Files.readAllLines(file)).containsExactly("reset-date=" + MONDAY, "FIXT.1.1 A",
                "FIXT.1.1 B C ");
    }

    @Test
    @DisplayName("T-0182: a line that is not a version and a CompID is never read as one")
    void aLineThatIsNotAnEntryIsRefused(final @TempDir Path dir) throws IOException {
        Path file = dir.resolve("sequence-resets");
        for (final String line : new String[] {"CLIENT1", "FIX.4.4 ", " CLIENT1"}) {
            Files.writeString(file, line + "\n");
            assertThatThrownBy(() -> new SequenceResets(file)).as(line).isInstanceOf(UncheckedIOException.class)
                    .hasMessageContaining(file.toString());
        }
    }

    private static List<SequenceResets.Awaited> awaited(final String... compIds) {
        return Stream.of(compIds).map(compId -> new SequenceResets.Awaited(compId, FIX44)).toList();
    }
}
