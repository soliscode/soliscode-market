package com.soliscode.market.eod;

import java.time.LocalDate;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class InMemoryEodWatermarkTest {

    private static final LocalDate DATE = LocalDate.of(2025, 1, 15);

    @Test
    void should_returnNegativeOne_when_noPositionWritten() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(-1L);
    }

    @Test
    void should_returnWrittenPosition_when_positionWritten() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        wm.writeAtomic(DATE, 42L);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(42L);
    }

    @Test
    void should_overwritePreviousPosition_when_writtenTwice() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        wm.writeAtomic(DATE, 10L);
        wm.writeAtomic(DATE, 99L);
        assertThat(wm.lastCommittedPosition(DATE)).isEqualTo(99L);
    }

    @Test
    void should_trackSeparatePositions_when_multipleDates() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        LocalDate date1 = LocalDate.of(2025, 1, 15);
        LocalDate date2 = LocalDate.of(2025, 1, 16);
        wm.writeAtomic(date1, 100L);
        wm.writeAtomic(date2, 200L);
        assertThat(wm.lastCommittedPosition(date1)).isEqualTo(100L);
        assertThat(wm.lastCommittedPosition(date2)).isEqualTo(200L);
    }

    @Test
    void should_returnNegativeOne_for_unknownDate_when_otherDatesPresent() {
        InMemoryEodWatermark wm = new InMemoryEodWatermark();
        wm.writeAtomic(DATE, 50L);
        assertThat(wm.lastCommittedPosition(DATE.plusDays(1))).isEqualTo(-1L);
    }
}
