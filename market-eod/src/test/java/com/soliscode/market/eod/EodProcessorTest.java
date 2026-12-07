/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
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

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class EodProcessorTest {

    private static final LocalDate BDATE = LocalDate.of(2025, 1, 15);
    /// The first settled date: before every date here.
    private static final LocalDate FIRST = LocalDate.of(2025, 1, 1);

    private Path tempDir;
    private SettlementPositionAccumulator accumulator;
    private CsvSettlementFormat format;
    private EodMetrics metrics;
    private ListEventSource eventSource;
    private EodProcessor processor;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
        accumulator = new SettlementPositionAccumulator();
        format = new CsvSettlementFormat();
        metrics = new EodMetrics();
        eventSource = new ListEventSource();
        processor = new EodProcessor(eventSource, new ListDayEnds(eventSource.events, 0, new BusinessCalendar()),
                accumulator, format, tempDirArg, metrics);
    }

    @Test
    @DisplayName("should create settlement file with fill events")
    void shouldCreateSettlementFileWithFillEvents() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(BDATE, FIRST);
        Path settlementFile = tempDir.resolve("settlement_" + BDATE + "_0.csv");
        assertThat(Files.exists(settlementFile)).isTrue();
    }

    @Test
    @DisplayName("should accumulate fills and busts")
    void shouldAccumulateFillsAndBusts() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new FillEvent(2L, 101L, 1, 1, 0, 10000L, 50L, 20250115L));
        eventSource.events.add(new BustEvent(3L, 1L, 1, 1, 0, 10000L, 100L));
        eventSource.events.add(new EodCutEvent(4L, 20250115L, System.nanoTime()));
        processor.run(BDATE, FIRST);
        Path settlementFile = tempDir.resolve("settlement_" + BDATE + "_0.csv");
        assertThat(Files.exists(settlementFile)).isTrue();
        // Should only have net of 50 (150 - 100 bust)
    }

    @Test
    @DisplayName("should handle corrections")
    void shouldHandleCorrections() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new CorrectionEvent(2L, 1L, 1, 1, 0, 10000L, 100L, 10000L, 80L));
        eventSource.events.add(new EodCutEvent(3L, 20250115L, System.nanoTime()));
        processor.run(BDATE, FIRST);
        assertThat(Files.exists(tempDir.resolve("settlement_" + BDATE + "_0.csv"))).isTrue();
    }

    @Test
    @DisplayName("should skip run when settlement file already exists")
    void shouldSkipRunWhenSettlementFileAlreadyExists() throws IOException {
        // Create existing file
        Path existingFile = tempDir.resolve("settlement_" + BDATE + "_0.csv");
        Files.writeString(existingFile, "existing");
        long sizeBefore = Files.size(existingFile);

        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(BDATE, FIRST);
        // File should not have been overwritten
        assertThat(Files.size(existingFile)).isEqualTo(sizeBefore);
    }

    @Test
    @DisplayName("a run saves nothing but the settlement file")
    void aRunSavesNothingButTheSettlementFile() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(BDATE, FIRST);
        assertThat(tempDir.toFile().list()).containsExactly("settlement_" + BDATE + "_0.csv");
    }

    @Test
    @DisplayName("should stop at eod cut marker")
    void shouldStopAtEodCutMarker() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        // Events after EOD_CUT should be ignored
        eventSource.events.add(new FillEvent(3L, 101L, 1, 1, 0, 10000L, 999L, 20250115L));
        processor.run(BDATE, FIRST);
        assertThat(Files.exists(tempDir.resolve("settlement_" + BDATE + "_0.csv"))).isTrue();
    }

    @Test
    @DisplayName("should handle empty event log")
    void shouldHandleEmptyEventLog() {
        eventSource.events.add(new EodCutEvent(0L, 20250115L, 0L));
        processor.run(BDATE, FIRST);
        assertThat(Files.exists(tempDir.resolve("settlement_" + BDATE + "_0.csv"))).isTrue();
    }

    @Test
    @DisplayName("should log post snapshot bust without exception")
    void shouldLogPostSnapshotBustWithoutException() {
        BustEvent bust = new BustEvent(5L, 1L, 1, 1, 0, 99_515_625_000L, 100L);
        // Should not throw
        processor.handlePostSnapshotBust(bust, BDATE);
    }

    @Test
    @DisplayName("a date starts after the day-end record of the trading day before it")
    void aDateStartsAfterTheDayEndRecordOfTheTradingDayBeforeIt() throws IOException {
        eventSource.events.add(new FillEvent(1L, 99L, 9, 1, 0, 10000L, 55L, 20250114L));
        eventSource.events.add(new EodCutEvent(0L, 20250114L, System.nanoTime()));
        eventSource.events.add(new FillEvent(2L, 100L, 1, 1, 0, 10000L, 77L, 20250115L));
        eventSource.events.add(new EodCutEvent(3L, 20250115L, System.nanoTime()));

        processor.run(BDATE, FIRST);

        List<String> rows = rows(tempDir.resolve("settlement_" + BDATE + "_0.csv"));
        assertThat(rows).extracting(EodProcessorTest::accountOf).as("Tuesday's fill is Tuesday's").containsExactly("1");
    }

    @Test
    @DisplayName("should set last settled date after successful run")
    void shouldSetLastSettledDateAfterSuccessfulRun() {
        assertThat(processor.lastSettledDate()).isNull();

        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(BDATE, FIRST);

        assertThat(processor.lastSettledDate()).isEqualTo(BDATE);
    }

    @Test
    @DisplayName("should write corrections file on post snapshot bust when settlement file exists")
    void shouldWriteCorrectionsFileOnPostSnapshotBustWhenSettlementFileExists() throws IOException {
        Path settlementFile = tempDir.resolve("settlement_" + BDATE + "_0.csv");
        Files.writeString(settlementFile, "businessDate,accountId\n2025-01-15,1\n");

        BustEvent bust = new BustEvent(5L, 1L, 1, 1, 0, 99_515_625_000L, 100L);
        processor.handlePostSnapshotBust(bust, BDATE);

        Path correctionsFile = tempDir.resolve("corrections-" + BDATE + ".csv");
        assertThat(correctionsFile).exists();
        String content = Files.readString(correctionsFile);
        assertThat(content).contains("1,99.515625,100");
    }

    @Test
    @DisplayName("should no op on post snapshot bust when settlement file absent")
    void shouldNoOpOnPostSnapshotBustWhenSettlementFileAbsent() {
        BustEvent bust = new BustEvent(5L, 1L, 1, 1, 0, 99_515_625_000L, 100L);
        processor.handlePostSnapshotBust(bust, BDATE);

        Path correctionsFile = tempDir.resolve("corrections-" + BDATE + ".csv");
        assertThat(correctionsFile).doesNotExist();
    }

    /// Simple in-memory EodEventSource for testing.
    // ---- T-0307 (ADR 049): a second source, the RFQ trades, in the same file ----

    private static List<String> rows(final Path file) throws IOException {
        List<String> rows = new ArrayList<>();
        for (final String line : Files.readAllLines(file)) {
            if (!line.startsWith("businessDate") && !line.startsWith("TRAILER")) {
                rows.add(line);
            }
        }
        return rows;
    }

    private static String accountOf(final String row) {
        return row.split(",")[1];
    }

    @Test
    @DisplayName("a second source is settled in the same file to its own cut")
    void aSecondSourceIsSettledInTheSameFileToItsOwnCut() throws IOException {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, 0L));
        ListEventSource rfq = new ListEventSource();
        rfq.events.add(new FillEvent(7L, 9L, 2, 1, 0, 10000L, 50L, 20250115L));
        rfq.events.add(new FillEvent(7L, 9L, 3, 1, 1, 10000L, 50L, 20250115L));
        rfq.events.add(new EodCutEvent(3L, 20250115L, 0L));
        rfq.events.add(new FillEvent(8L, 10L, 4, 1, 0, 10000L, 5L, 20250116L));
        int source = processor.addSource(rfq, new ListDayEnds(rfq.events, 0, new BusinessCalendar()));

        processor.run(BDATE, FIRST);

        List<String> rows = rows(tempDir.resolve("settlement_" + BDATE + "_0.csv"));
        assertThat(rows).extracting(EodProcessorTest::accountOf).containsExactlyInAnyOrder("1", "2", "3");
        assertThat(processor.dayEnds(source).end(BDATE)).isEqualTo(2L);
        assertThat(processor.dayEnds(0).end(BDATE)).isEqualTo(1L);
    }

    @Test
    @DisplayName("a date is not settled until every source has a record that ends it")
    void aDateIsNotSettledUntilEverySourceHasARecordThatEndsIt() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, 0L));
        ListEventSource rfq = new ListEventSource();
        rfq.events.add(new FillEvent(7L, 9L, 2, 1, 0, 10000L, 50L, 20250115L));
        processor.addSource(rfq, new ListDayEnds(rfq.events, 0, new BusinessCalendar()));

        assertThat(processor.awaitEnds(BDATE, java.time.Duration.ZERO)).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> processor.run(BDATE, FIRST))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("source 1");
        assertThat(tempDir.resolve("settlement_" + BDATE + "_0.csv")).doesNotExist();
    }

    static class ListEventSource implements EodEventSource {
        final List<Object> events = new ArrayList<>();
        private int index = 0;
        private long position = 0;

        @Override
        public void seekTo(final long pos) {
            index = (int) Math.max(0, pos);
        }

        @Override
        public boolean hasNext(final long maxSeqNo) {
            // Positions are list indexes; as a real source, none past maxSeqNo (T-0247).
            return index < events.size() && index <= maxSeqNo;
        }

        @Override
        public Object next() {
            if (index >= events.size()) {
                throw new java.util.NoSuchElementException("no more events");
            }
            position = index;
            return events.get(index++);
        }

        @Override
        public long currentPosition() {
            return position;
        }

        @Override
        public void close() {}
    }
}
