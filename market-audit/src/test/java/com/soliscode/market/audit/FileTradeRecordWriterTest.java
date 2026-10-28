package com.soliscode.market.audit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.PriceScale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@Tag("unit")
class FileTradeRecordWriterTest {

    private Path tempDir;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
    }

    private TradeRecord sample() {
        return new TradeRecord(42L, 1, 0, PriceScale.UNIT, 100L, 100L, 0L, 999_000_000L);
    }

    @Test
    void should_writeRecordToFile() throws IOException {
        FileTradeRecordWriter writer = new FileTradeRecordWriter(
            tempDir, TradeRecordFormatter.Format.CSV, new AuditMetrics());
        writer.write(sample());
        writer.flush();
        writer.close();

        // Find the written file
        List<Path> files = Files.list(tempDir)
            .filter(p -> p.getFileName().toString().startsWith("trades-"))
            .toList();
        assertThat(files).hasSize(1);
        String content = Files.readString(files.get(0));
        assertThat(content).contains("42,1,0,1,100,100,0,999000000");
    }

    @Test
    void should_writeMultipleRecords() throws IOException {
        FileTradeRecordWriter writer = new FileTradeRecordWriter(
            tempDir, TradeRecordFormatter.Format.CSV, new AuditMetrics());
        writer.write(sample());
        writer.write(new TradeRecord(99L, 2, 1, 2 * PriceScale.UNIT, 50L, 50L, 0L, 0L));
        writer.flush();
        writer.close();

        List<Path> files = Files.list(tempDir)
            .filter(p -> p.getFileName().toString().startsWith("trades-"))
            .toList();
        String content = Files.readString(files.get(0));
        assertThat(content.split("\n")).hasSize(2);
    }

    @Test
    void should_writeJsonFormat() throws IOException {
        FileTradeRecordWriter writer = new FileTradeRecordWriter(
            tempDir, TradeRecordFormatter.Format.JSON, new AuditMetrics());
        writer.write(sample());
        writer.flush();
        writer.close();

        List<Path> files = Files.list(tempDir)
            .filter(p -> p.getFileName().toString().startsWith("trades-"))
            .toList();
        String content = Files.readString(files.get(0));
        assertThat(content).contains("\"orderId\":42");
    }

    @Test
    void should_closeIdempotently() {
        FileTradeRecordWriter writer = new FileTradeRecordWriter(
            tempDir, TradeRecordFormatter.Format.CSV, new AuditMetrics());
        assertThatCode(() -> {
            writer.close();
            writer.close();
        }).doesNotThrowAnyException();
    }

    @Test
    void should_flushWithoutError_whenNoRecordsWritten() {
        FileTradeRecordWriter writer = new FileTradeRecordWriter(
            tempDir, TradeRecordFormatter.Format.CSV, new AuditMetrics());
        assertThatCode(writer::flush).doesNotThrowAnyException();
        writer.close();
    }

    @Test
    void should_countWriteError_andNotThrow_whenOutputUnwritable() throws IOException {
        // Point the output dir at a regular file so resolving the daily log path
        // yields a path under a non-directory: Files.newBufferedWriter then throws
        // IOException, which the writer must log + count, never propagate.
        Path notADir = tempDir.resolve("blocker.txt");
        Files.writeString(notADir, "x");

        CountingMetrics metrics = new CountingMetrics();
        FileTradeRecordWriter writer = new FileTradeRecordWriter(
            notADir, TradeRecordFormatter.Format.CSV, metrics);

        assertThatCode(() -> writer.write(sample())).doesNotThrowAnyException();

        assertThat(metrics.writeErrors).isEqualTo(1);
        writer.close();
    }

    /// AuditMetrics that records how many times incrementWriteErrors() is called.
    private static final class CountingMetrics extends AuditMetrics {
        private int writeErrors;

        @Override
        public void incrementWriteErrors() {
            writeErrors++;
        }
    }
}
