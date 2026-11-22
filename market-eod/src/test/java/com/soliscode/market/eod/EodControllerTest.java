/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.FillEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0247 — a business date is settled up to its `EOD_CUT` marker, found in the event source; a
/// date whose cut is recorded is settled up to that cut again.
@Tag("unit")
class EodControllerTest {

    private static final LocalDate DAY = LocalDate.of(2025, 1, 15);

    private Path dir;
    private EodProcessorTest.ListEventSource events;
    private InMemoryEodWatermark watermark;
    private EodProcessor processor;
    private final List<long[]> asked = new ArrayList<>();

    @BeforeEach
    void setUp(final @TempDir Path dirArg) {
        dir = dirArg;
        events = new EodProcessorTest.ListEventSource();
        watermark = new InMemoryEodWatermark();
        processor = new EodProcessor(events, watermark, new SettlementPositionAccumulator(), new CsvSettlementFormat(),
                dirArg, new EodMetrics());
    }

    @Test
    @DisplayName("a date is settled up to its marker and what traded after it is not in its file")
    void aDateIsSettledUpToItsMarkerAndWhatTradedAfterItIsNotInItsFile() throws Exception {
        events.events.add(new FillEvent(1L, 100L, 7, 1, 0, 10_000L, 10L, 20250115L));
        events.events.add(new EodCutEvent(2L, 20250115L, 0L));
        events.events.add(new FillEvent(3L, 101L, 7, 1, 0, 10_000L, 99L, 20250116L));

        // The test source's positions are list indexes: the marker is at 1.
        new EodController(locator(1L), processor).settle(DAY);

        assertThat(asked).hasSize(1);
        assertThat(asked.get(0)[0]).isEqualTo(20250115L);
        assertThat(watermark.lastCommittedPosition(DAY)).as("the cut is the marker's position").isEqualTo(1L);
        List<String> rows = Files.readAllLines(dir.resolve("settlement_2025-01-15_0.csv"));
        assertThat(String.join("\n", rows)).contains(",10,").doesNotContain(",99,");
    }

    @Test
    @DisplayName("a date whose cut is recorded is settled up to that cut without looking for its marker")
    void aDateWhoseCutIsRecordedIsSettledUpToThatCutWithoutLookingForItsMarker() {
        watermark.writeAtomic(DAY, 1L);
        events.events.add(new FillEvent(1L, 100L, 7, 1, 0, 10_000L, 10L, 20250115L));

        new EodController(locator(-1L), processor).settle(DAY);

        assertThat(asked).isEmpty();
        assertThat(Files.exists(dir.resolve("settlement_2025-01-15_0.csv"))).isTrue();
    }

    @Test
    @DisplayName("a marker that does not come fails the run and records no cut")
    void aMarkerThatDoesNotComeFailsTheRunAndRecordsNoCut() {
        assertThatThrownBy(() -> new EodController(locator(-1L), processor).settle(DAY))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no EOD_CUT marker for 2025-01-15");
        assertThat(watermark.lastCommittedPosition(DAY)).isEqualTo(-1L);
        assertThat(Files.exists(dir.resolve("settlement_2025-01-15_0.csv"))).isFalse();
    }

    /// T-0307 (ADR 049): the RFQ source's marker is awaited too, and its trades go in the same file.
    @Test
    @DisplayName("a second sources marker is awaited and its trades are in the file")
    void aSecondSourcesMarkerIsAwaitedAndItsTradesAreInTheFile() throws Exception {
        events.events.add(new FillEvent(1L, 100L, 7, 1, 0, 10_000L, 10L, 20250115L));
        events.events.add(new EodCutEvent(2L, 20250115L, 0L));
        EodProcessorTest.ListEventSource rfq = new EodProcessorTest.ListEventSource();
        rfq.events.add(new FillEvent(5L, 9L, 8, 1, 1, 10_000L, 33L, 20250115L));
        rfq.events.add(new EodCutEvent(6L, 20250115L, 0L));
        InMemoryEodWatermark rfqCuts = new InMemoryEodWatermark();
        int source = processor.addSource(rfq, rfqCuts);
        EodController controller = new EodController(locator(1L), processor);
        controller.addSourceCuts(source, locator(1L));

        controller.settle(DAY);

        assertThat(asked).hasSize(2);
        assertThat(rfqCuts.lastCommittedPosition(DAY)).isEqualTo(1L);
        List<String> rows = Files.readAllLines(dir.resolve("settlement_2025-01-15_0.csv"));
        assertThat(String.join("\n", rows)).contains(",10,").contains(",33,");
    }

    /// T-0307: a second source whose marker does not come fails the run, before any file.
    @Test
    @DisplayName("a second sources missing marker fails the run")
    void aSecondSourcesMissingMarkerFailsTheRun() {
        events.events.add(new EodCutEvent(2L, 20250115L, 0L));
        int source = processor.addSource(new EodProcessorTest.ListEventSource(), new InMemoryEodWatermark());
        EodController controller = new EodController(locator(0L), processor);
        controller.addSourceCuts(source, locator(-1L));

        assertThatThrownBy(() -> controller.settle(DAY)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("source 1");
        assertThat(Files.exists(dir.resolve("settlement_2025-01-15_0.csv"))).isFalse();
    }

    private EodCutLocator locator(final long position) {
        return (date, after) -> {
            asked.add(new long[] {date.getYear() * 10_000L + date.getMonthValue() * 100L + date.getDayOfMonth(),
                    after});
            return position;
        };
    }
}
