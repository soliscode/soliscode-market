/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0238 — the record of the last business date for which end of day was completed.
@Tag("unit")
class EndOfDayLedgerTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 1, 6);

    @Test
    @DisplayName("an empty ledger has completed nothing")
    void anEmptyLedgerHasCompletedNothing() {
        EndOfDayLedger ledger = new EndOfDayLedger(null);

        assertThat(ledger.lastCompleted()).isNull();
        assertThat(ledger.isCompleted(MONDAY)).isFalse();
        assertThat(ledger.isDurable()).isFalse();
    }

    @Test
    @DisplayName("a completed date covers itself and earlier dates not later ones")
    void aCompletedDateCoversItselfAndEarlierDatesNotLaterOnes() {
        EndOfDayLedger ledger = new EndOfDayLedger(null);

        ledger.markCompleted(TUESDAY);

        assertThat(ledger.isCompleted(TUESDAY)).isTrue();
        assertThat(ledger.isCompleted(MONDAY)).isTrue();
        assertThat(ledger.isCompleted(TUESDAY.plusDays(1))).isFalse();
    }

    @Test
    @DisplayName("an earlier date does not move the record back")
    void anEarlierDateDoesNotMoveTheRecordBack() {
        EndOfDayLedger ledger = new EndOfDayLedger(null);
        ledger.markCompleted(TUESDAY);

        ledger.markCompleted(MONDAY);

        assertThat(ledger.lastCompleted()).isEqualTo(TUESDAY);
    }

    @Test
    @DisplayName("with a directory the record survives a restart")
    void withADirectoryTheRecordSurvivesARestart(final @TempDir Path dir) throws IOException {
        Path stateDir = dir.resolve("state").resolve("end-of-day");
        EndOfDayLedger first = new EndOfDayLedger(stateDir);
        assertThat(first.isDurable()).isTrue();
        first.markCompleted(MONDAY);

        EndOfDayLedger afterRestart = new EndOfDayLedger(stateDir);

        assertThat(afterRestart.lastCompleted()).isEqualTo(MONDAY);
        assertThat(afterRestart.isCompleted(MONDAY)).isTrue();
        assertThat(Files.readString(stateDir.resolve("end-of-day.last"))).isEqualTo("2026-01-05");
        assertThat(stateDir.resolve("end-of-day.last.tmp")).as("replaced atomically").doesNotExist();
    }

    @Test
    @DisplayName("a record that cannot be read is treated as empty")
    void aRecordThatCannotBeReadIsTreatedAsEmpty(final @TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("end-of-day.last"), "not a date");

        EndOfDayLedger ledger = new EndOfDayLedger(dir);

        assertThat(ledger.lastCompleted()).isNull();
        ledger.markCompleted(MONDAY);
        assertThat(new EndOfDayLedger(dir).lastCompleted()).isEqualTo(MONDAY);
    }
}
