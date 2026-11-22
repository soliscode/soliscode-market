/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class InMemoryEodWatermarkTest {

    private static final LocalDate DATE = LocalDate.of(2025, 1, 15);

    @Test
    @DisplayName("should return negative one when no position written")
    void shouldReturnNegativeOneWhenNoPositionWritten() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(-1L);
    }

    @Test
    @DisplayName("should return written position when position written")
    void shouldReturnWrittenPositionWhenPositionWritten() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        wm.writeAtomic(DATE, 42L);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(42L);
    }

    @Test
    @DisplayName("should overwrite previous position when written twice")
    void shouldOverwritePreviousPositionWhenWrittenTwice() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        wm.writeAtomic(DATE, 10L);
        wm.writeAtomic(DATE, 99L);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(99L);
    }

    @Test
    @DisplayName("should track separate positions when multiple dates")
    void shouldTrackSeparatePositionsWhenMultipleDates() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        LocalDate date1 = LocalDate.of(2025, 1, 15);
        LocalDate date2 = LocalDate.of(2025, 1, 16);
        wm.writeAtomic(date1, 100L);
        wm.writeAtomic(date2, 200L);
        assertThat(wm.lastCommittedPosition(date1)).isEqualTo(100L);
        assertThat(wm.lastCommittedPosition(date2)).isEqualTo(200L);
    }

    @Test
    @DisplayName("should return negative one for unknown date when other dates present")
    void shouldReturnNegativeOneForUnknownDateWhenOtherDatesPresent() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        wm.writeAtomic(DATE, 50L);
        assertThat(wm.lastCommittedPosition(DATE.plusDays(1))).isEqualTo(-1L);
    }
}
