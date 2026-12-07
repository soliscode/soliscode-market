/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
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
    private static final LocalDate FIRST = LocalDate.of(2025, 1, 1);
    private static final Duration WAIT = Duration.ofMillis(50);

    private Path dir;
    private EodProcessorTest.ListEventSource events;
    private EodProcessor processor;

    @BeforeEach
    void setUp(final @TempDir Path dirArg) {
        dir = dirArg;
        events = new EodProcessorTest.ListEventSource();
        processor = new EodProcessor(events, new ListDayEnds(events.events, 0, new BusinessCalendar()),
                new SettlementPositionAccumulator(), new CsvSettlementFormat(), dirArg, new EodMetrics());
    }

    @Test
    @DisplayName("a date is settled up to its day-end record and what traded after it is not in its file")
    void aDateIsSettledUpToItsDayEndRecordAndWhatTradedAfterItIsNotInItsFile() throws Exception {
        events.events.add(new FillEvent(1L, 100L, 7, 1, 0, 10_000L, 10L, 20250115L));
        events.events.add(new EodCutEvent(2L, 20250115L, 0L));
        events.events.add(new FillEvent(3L, 101L, 7, 1, 0, 10_000L, 99L, 20250116L));

        new EodController(processor, WAIT).settle(DAY, FIRST);

        List<String> rows = Files.readAllLines(dir.resolve("settlement_2025-01-15_0.csv"));
        assertThat(String.join("\n", rows)).contains(",10,").doesNotContain(",99,");
        assertThat(new EodController(processor, WAIT).isSettled(DAY, FIRST)).isTrue();
    }

    @Test
    @DisplayName("a day-end record that does not come fails the run and writes nothing")
    void aDayEndRecordThatDoesNotComeFailsTheRunAndWritesNothing() {
        events.events.add(new FillEvent(1L, 100L, 7, 1, 0, 10_000L, 10L, 20250115L));

        assertThatThrownBy(() -> new EodController(processor, WAIT).settle(DAY, FIRST))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no day-end record of 2025-01-15");
        assertThat(dir.toFile().list()).isEmpty();
    }

    /// T-0307 (ADR 049): the RFQ source's day end is awaited too, and its trades go in the same file.
    @Test
    @DisplayName("a second sources day end is awaited and its trades are in the file")
    void aSecondSourcesDayEndIsAwaitedAndItsTradesAreInTheFile() throws Exception {
        events.events.add(new FillEvent(1L, 100L, 7, 1, 0, 10_000L, 10L, 20250115L));
        events.events.add(new EodCutEvent(2L, 20250115L, 0L));
        EodProcessorTest.ListEventSource rfq = new EodProcessorTest.ListEventSource();
        rfq.events.add(new FillEvent(5L, 9L, 8, 1, 1, 10_000L, 33L, 20250115L));
        rfq.events.add(new EodCutEvent(6L, 20250115L, 0L));
        processor.addSource(rfq, new ListDayEnds(rfq.events, 0, new BusinessCalendar()));

        new EodController(processor, WAIT).settle(DAY, FIRST);

        List<String> rows = Files.readAllLines(dir.resolve("settlement_2025-01-15_0.csv"));
        assertThat(String.join("\n", rows)).contains(",10,").contains(",33,");
    }

    /// T-0307: a second source whose day end does not come fails the run, before any file.
    @Test
    @DisplayName("a second sources missing day end fails the run")
    void aSecondSourcesMissingDayEndFailsTheRun() {
        events.events.add(new EodCutEvent(2L, 20250115L, 0L));
        EodProcessorTest.ListEventSource rfq = new EodProcessorTest.ListEventSource();
        processor.addSource(rfq, new ListDayEnds(rfq.events, 0, new BusinessCalendar()));

        assertThatThrownBy(() -> new EodController(processor, WAIT).settle(DAY, FIRST))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("source 1");
        assertThat(Files.exists(dir.resolve("settlement_2025-01-15_0.csv"))).isFalse();
    }
}
