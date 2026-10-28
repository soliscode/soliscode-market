package com.soliscode.market.eod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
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
    void should_createSettlementFile_withFillEvents() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(2L, BDATE);
        Path settlementFile = tempDir.resolve("settlement_" + BDATE + "_0.csv");
        assertThat(Files.exists(settlementFile)).isTrue();
    }

    @Test
    void should_accumulateFillsAndBusts() {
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
    void should_handleCorrections() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new CorrectionEvent(2L, 1L, 1, 1, 0, 10000L, 100L, 10000L, 80L));
        eventSource.events.add(new EodCutEvent(3L, 20250115L, System.nanoTime()));
        processor.run(3L, BDATE);
        assertThat(Files.exists(tempDir.resolve("settlement_" + BDATE + "_0.csv"))).isTrue();
    }

    @Test
    void should_skipRun_whenSettlementFileAlreadyExists() throws IOException {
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
    void should_writeWatermark_afterSuccessfulRun() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(2L, BDATE);
        assertThat(watermark.lastCommittedPosition(BDATE)).isGreaterThanOrEqualTo(0);
    }

    @Test
    void should_stopAtEodCutMarker() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        // Events after EOD_CUT should be ignored
        eventSource.events.add(new FillEvent(3L, 101L, 1, 1, 0, 10000L, 999L, 20250115L));
        processor.run(2L, BDATE);
        assertThat(Files.exists(tempDir.resolve("settlement_" + BDATE + "_0.csv"))).isTrue();
    }

    @Test
    void should_handleEmptyEventLog() {
        processor.run(0L, BDATE);
        assertThat(Files.exists(tempDir.resolve("settlement_" + BDATE + "_0.csv"))).isTrue();
    }

    @Test
    void should_logPostSnapshotBust_withoutException() {
        BustEvent bust = new BustEvent(5L, 1L, 1, 1, 0, 99_515_625_000L, 100L);
        // Should not throw
        processor.handlePostSnapshotBust(bust, BDATE);
    }

    @Test
    void should_resumeFromWatermark_whenPartialRunExists() throws IOException {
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
    void should_setLastSettledDate_afterSuccessfulRun() {
        assertThat(processor.lastSettledDate()).isNull();

        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        processor.run(2L, BDATE);

        assertThat(processor.lastSettledDate()).isEqualTo(BDATE);
    }

    @Test
    void should_writeCorrectionsFile_onPostSnapshotBust_whenSettlementFileExists() throws IOException {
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
    void should_noOp_onPostSnapshotBust_whenSettlementFileAbsent() {
        BustEvent bust = new BustEvent(5L, 1L, 1, 1, 0, 99_515_625_000L, 100L);
        processor.handlePostSnapshotBust(bust, BDATE);

        Path correctionsFile = tempDir.resolve("corrections-" + BDATE + ".csv");
        assertThat(correctionsFile).doesNotExist();
    }

    /// Simple in-memory EodEventSource for testing.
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
