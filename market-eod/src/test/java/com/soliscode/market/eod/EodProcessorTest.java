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

    private Path tempDir;
    private InMemoryEodWatermark watermark;
    private SettlementPositionAccumulator accumulator;
    private CsvSettlementFormat format;
    private EodMetrics metrics;
    private ListEventSource eventSource;
    private EodProcessor processor;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
        watermark = new InMemoryEodWatermark();
        accumulator = new SettlementPositionAccumulator();
        format = new CsvSettlementFormat();
        metrics = new EodMetrics();
        eventSource = new ListEventSource();
        processor = new EodProcessor(eventSource, watermark, accumulator, format, tempDirArg, metrics);
    }

    @Test
    @DisplayName("should create settlement file with fill events")
    void shouldCreateSettlementFileWithFillEvents() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(2L, BDATE);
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
        processor.run(4L, BDATE);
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
        processor.run(3L, BDATE);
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
        processor.run(2L, BDATE);
        // File should not have been overwritten
        assertThat(Files.size(existingFile)).isEqualTo(sizeBefore);
    }

    @Test
    @DisplayName("should write watermark after successful run")
    void shouldWriteWatermarkAfterSuccessfulRun() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(2L, BDATE);
        assertThat(watermark.lastCommittedPosition(BDATE)).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("should stop at eod cut marker")
    void shouldStopAtEodCutMarker() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        // Events after EOD_CUT should be ignored
        eventSource.events.add(new FillEvent(3L, 101L, 1, 1, 0, 10000L, 999L, 20250115L));
        processor.run(2L, BDATE);
        assertThat(Files.exists(tempDir.resolve("settlement_" + BDATE + "_0.csv"))).isTrue();
    }

    @Test
    @DisplayName("should handle empty event log")
    void shouldHandleEmptyEventLog() {
        processor.run(0L, BDATE);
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
    @DisplayName("should resume from watermark when partial run exists")
    void shouldResumeFromWatermarkWhenPartialRunExists() throws IOException {
        // Event at index 0 is a non-fill irrelevant event; event at index 1 is a fill.
        // Seed the watermark so the processor resumes from position 1 (skips index 0).
        watermark.writeAtomic(BDATE.minusDays(1), 1);
        // Events: index 0 would be skipped, index 1 is the fill
        eventSource.events.add(new EodCutEvent(0L, 20250114L, System.nanoTime())); // index 0 -- skipped
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 77L, 20250115L)); // index 1
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));

        // Watermark for today's date is -1 (not set), so processor resumes from 0.
        // To truly test resume, we need watermark for BDATE to return 1.
        watermark.writeAtomic(BDATE, 1);
        processor.run(2L, BDATE);

        Path settlementFile = tempDir.resolve("settlement_" + BDATE + "_0.csv");
        assertThat(settlementFile).exists();
        String content = Files.readString(settlementFile);
        // Only event at index 1 (fill qty=77) was processed; index 0 (EodCutEvent) was skipped
        assertThat(content).contains("77");
    }

    @Test
    @DisplayName("should set last settled date after successful run")
    void shouldSetLastSettledDateAfterSuccessfulRun() {
        assertThat(processor.lastSettledDate()).isNull();

        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(2L, BDATE);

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
        InMemoryEodWatermark rfqCuts = new InMemoryEodWatermark();
        int source = processor.addSource(rfq, rfqCuts);

        processor.run(new long[] {1L, 2L}, BDATE);

        List<String> rows = rows(tempDir.resolve("settlement_" + BDATE + "_0.csv"));
        assertThat(rows).extracting(EodProcessorTest::accountOf).containsExactlyInAnyOrder("1", "2", "3");
        assertThat(processor.committedCut(source, BDATE)).isEqualTo(2L);
        assertThat(processor.committedCut(BDATE)).isEqualTo(1L);
    }

    @Test
    @DisplayName("a rerun after one sources cut reads that cut again and the other to its marker")
    void aRerunAfterOneSourcesCutReadsThatCutAgainAndTheOtherToItsMarker() throws IOException {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, 0L));
        eventSource.events.add(new FillEvent(3L, 101L, 5, 1, 0, 10000L, 100L, 20250116L));
        ListEventSource rfq = new ListEventSource();
        rfq.events.add(new FillEvent(7L, 9L, 2, 1, 0, 10000L, 50L, 20250115L));
        rfq.events.add(new EodCutEvent(3L, 20250115L, 0L));
        InMemoryEodWatermark rfqCuts = new InMemoryEodWatermark();
        processor.addSource(rfq, rfqCuts);
        // The first run committed matching's cut and stopped.
        watermark.writeAtomic(BDATE, 1L);

        processor.run(new long[] {0L, 1L}, BDATE);

        List<String> rows = rows(tempDir.resolve("settlement_" + BDATE + "_0.csv"));
        assertThat(rows).extracting(EodProcessorTest::accountOf).containsExactlyInAnyOrder("1", "2");
        assertThat(rfqCuts.lastCommittedPosition(BDATE)).isEqualTo(1L);
    }

    @Test
    @DisplayName("a sources floor keeps its earlier events out even for a missed date")
    void aSourcesFloorKeepsItsEarlierEventsOutEvenForAMissedDate() throws IOException {
        ListEventSource rfq = new ListEventSource();
        // Two legs journaled before the upgrade, then one after it.
        rfq.events.add(new FillEvent(7L, 9L, 0, 1, 0, 10000L, 50L, 20250114L));
        rfq.events.add(new FillEvent(7L, 9L, 0, 1, 1, 10000L, 50L, 20250114L));
        rfq.events.add(new FillEvent(8L, 10L, 6, 1, 0, 10000L, 20L, 20250114L));
        rfq.events.add(new EodCutEvent(4L, 20250114L, 0L));
        InMemoryEodWatermark rfqCuts = new InMemoryEodWatermark();
        rfqCuts.recordFloor(2L);
        processor.addSource(rfq, rfqCuts);
        LocalDate missed = BDATE.minusDays(1);

        processor.run(new long[] {0L, 3L}, missed);

        List<String> rows = rows(tempDir.resolve("settlement_" + missed + "_0.csv"));
        assertThat(rows).extracting(EodProcessorTest::accountOf).containsExactly("6");
        assertThat(rfqCuts.positionBefore(BDATE)).isEqualTo(3L);
    }

    @Test
    @DisplayName("a floor once recorded is kept and zero for an empty journal")
    void aFloorOnceRecordedIsKeptAndZeroForAnEmptyJournal() {
        InMemoryEodWatermark rfqCuts = new InMemoryEodWatermark();
        assertThat(rfqCuts.hasFloor()).isFalse();

        rfqCuts.recordFloor(0L);
        rfqCuts.clear();

        assertThat(rfqCuts.hasFloor()).isTrue();
        assertThat(rfqCuts.floor()).isZero();
    }

    @Test
    @DisplayName("a file watermarks floor survives a reopen and the test reset")
    void aFileWatermarksFloorSurvivesAReopenAndTheTestReset() {
        FileEodWatermark cuts = new FileEodWatermark(tempDir, 15);
        assertThat(cuts.hasFloor()).isFalse();
        cuts.recordFloor(42L);
        cuts.writeAtomic(BDATE, 50L);

        FileEodWatermark reopened = new FileEodWatermark(tempDir, 15);
        reopened.clear();

        assertThat(reopened.hasFloor()).isTrue();
        assertThat(reopened.floor()).isEqualTo(42L);
        assertThat(reopened.committed()).isEmpty();
        assertThat(new FileEodWatermark(tempDir, 0).hasFloor()).isFalse();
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
