package com.soliscode.market.audit;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

/// Appends trade records to a rolling log file.
///
/// Output file path: `{audit.trade-record-dir`/trades-{date}.log}
/// Rolling: daily rotation based on file date.
/// Format: delegated to TradeRecordFormatter.
///
/// Uses a BufferedWriter with explicit flush() calls after each batch.
/// The write() method appends the formatted record followed by a newline.
/// I/O errors are logged and counted via AuditMetrics but do not crash
/// the consumer thread.
public class FileTradeRecordWriter implements VenueClockAware, TradeRecordWriterImpl {

    private static final Logger log = LoggerFactory.getLogger(FileTradeRecordWriter.class);

    private final Path outputDir;
    private final TradeRecordFormatter formatter;
    private final AuditMetrics metrics;
    private @Nullable BufferedWriter writer;
    private @Nullable LocalDate currentDate;

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates a file-based trade record writer.
    ///
    /// @param outputDirArg directory for daily trade log files
    /// @param format output format (CSV or JSON)
    /// @param metricsArg audit metrics counters
    public FileTradeRecordWriter(
            final Path outputDirArg,
            final TradeRecordFormatter.Format format,
            final AuditMetrics metricsArg) {
        this.outputDir = outputDirArg;
        this.formatter = new TradeRecordFormatter(format);
        this.metrics = metricsArg;
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    @Override
    public void write(final TradeRecord record) {
        CharSequence formatted = formatter.format(record);
        try {
            BufferedWriter w = ensureWriter();
            w.append(formatted);
            w.newLine();
        } catch (IOException e) {
            log.error("Failed to write trade record: {}", e.getMessage());
            metrics.incrementWriteErrors();
        }
    }

    @Override
    public void flush() {
        try {
            if (writer != null) {
                writer.flush();
            }
        } catch (IOException e) {
            log.error("Failed to flush trade record writer: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        flush();
        try {
            if (writer != null) {
                writer.close();
                writer = null;
            }
        } catch (IOException e) {
            log.error("Failed to close trade record writer: {}", e.getMessage());
        }
    }

    private BufferedWriter ensureWriter() throws IOException {
        LocalDate today = LocalDate.ofInstant(venueClock.instant(), ZoneOffset.UTC);
        BufferedWriter w = writer;
        if (w == null || !today.equals(currentDate)) {
            if (w != null) {
                w.close();
            }
            currentDate = today;
            Path outputFile = outputDir.resolve("trades-" + today + ".log");
            w = Files.newBufferedWriter(outputFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            writer = w;
        }
        return w;
    }
}
