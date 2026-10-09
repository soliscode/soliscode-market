package com.soliscode.market.eod;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.RealTime;

/// Tails the event log from the start of the business day (or from the EodWatermark
/// position if a watermark exists and the settlement file is absent), accumulates
/// fill/bust/correction events up to the EOD_CUT sequence number, and writes
/// the settlement file atomically.
///
/// Thread safety: single-threaded; called from EodController on the EOD controller thread.
public class EodProcessor {

    private static final Logger log = LoggerFactory.getLogger(EodProcessor.class);

    private final EodEventSource eventSource;
    private final EodWatermark watermark;
    private final SettlementPositionAccumulator accumulator;
    private final SettlementFormat format;
    private final Path outputDir;
    private final EodMetrics metrics;

    private volatile @Nullable LocalDate lastSettledDate;

    /// Creates a new EOD processor.
    ///
    /// @param eventSourceArg source of fill, bust, correction, and cut events
    /// @param watermarkArg durable watermark for resume-after-crash
    /// @param accumulatorArg position accumulator for building settlement records
    /// @param formatArg output format for settlement files
    /// @param outputDirArg directory for settlement file output
    /// @param metricsArg EOD metrics counters
    public EodProcessor(
            final EodEventSource eventSourceArg,
            final EodWatermark watermarkArg,
            final SettlementPositionAccumulator accumulatorArg,
            final SettlementFormat formatArg,
            final Path outputDirArg,
            final EodMetrics metricsArg) {
        this.eventSource = eventSourceArg;
        this.watermark = watermarkArg;
        this.accumulator = accumulatorArg;
        this.format = formatArg;
        this.outputDir = outputDirArg;
        this.metrics = metricsArg;
    }

    /// Main entry point. Checks settlement file existence, loads watermark, tails event log,
    /// calls accumulator.accumulate(event) for each event up to cutSeqNo, then writes the
    /// settlement file and watermark atomically.
    ///
    /// @param cutSeqNo the sequence number of the EOD_CUT marker
    /// @param businessDate the business date being settled
    public void run(final long cutSeqNo, final LocalDate businessDate) {
        long startMs = RealTime.millis();
        log.info("EOD_PROCESSOR_STARTED: date={} cutSeqNo={}", businessDate, cutSeqNo);

        // Check for existing settlement file (idempotency)
        Path settlementFile = settlementFilePath(businessDate);
        if (Files.exists(settlementFile)) {
            log.info("Settlement file already exists for {}: skipping accumulation", businessDate);
            return;
        }

        // Resume from watermark if partial run
        long resumePosition = watermark.lastCommittedPosition(businessDate);
        if (resumePosition < 0) {
            resumePosition = 0;
        }

        accumulator.reset();

        // Tail event log from resumePosition to cutSeqNo
        eventSource.seekTo(resumePosition);
        while (eventSource.hasNext(cutSeqNo)) {
            Object event = eventSource.next();
            if (event instanceof FillEvent fill) {
                accumulator.accumulateFill(fill);
                metrics.incrementFillsAccumulated();
            } else if (event instanceof BustEvent bust) {
                accumulator.applyBust(bust);
                metrics.incrementBustsApplied();
            } else if (event instanceof CorrectionEvent correction) {
                accumulator.applyCorrection(correction);
                metrics.incrementCorrectionsApplied();
            } else if (event instanceof EodCutEvent cut) {
                log.info("EOD_CUT marker reached: seqNo={}", cut.seqNo());
                break;
            }
        }

        // Build settlement records
        LocalDate settlementDate = businessDate.plusDays(2); // T+2 default; configurable in market-app
        List<SettlementRecord> records = accumulator.buildRecords(businessDate, settlementDate);

        // Write settlement file atomically
        writeSettlementFileAtomic(businessDate, records);

        // Write watermark
        watermark.writeAtomic(businessDate, eventSource.currentPosition());

        this.lastSettledDate = businessDate;

        long durationMs = RealTime.millis() - startMs;
        metrics.incrementSettlementFilesWritten();
        metrics.recordProcessingDurationMs(durationMs);
        log.info("EOD_PROCESSOR_COMPLETE: date={} records={} durationMs={}",
                 businessDate, records.size(), durationMs);
    }

    /// Returns the business date of the most recent completed settlement run, or null if none.
    ///
    /// @return last settled business date, or null
    public @Nullable LocalDate lastSettledDate() {
        return lastSettledDate;
    }

    /// Called when a bust event is detected after the settlement file has been written.
    /// Guards on the settlement file existing (confirming this is truly post-snapshot), then
    /// writes or appends to `corrections-<date>.csv` atomically for regulatory reporting.
    ///
    /// @param event the bust event detected after settlement
    /// @param businessDate the business date of the original settlement
    public void handlePostSnapshotBust(final BustEvent event, final LocalDate businessDate) {
        Path settlementFile = settlementFilePath(businessDate);
        if (!Files.exists(settlementFile)) {
            log.debug("handlePostSnapshotBust: settlement file absent for {} — skipping", businessDate);
            return;
        }
        log.warn("Post-settlement bust detected: fillId={} fillPrice={} fillQty={} date={}",
                 event.fillSeqNo(), event.fillPrice(), event.fillQuantity(), businessDate);
        writeCorrectionFileAtomic(event, businessDate);
    }

    private void writeCorrectionFileAtomic(final BustEvent event, final LocalDate businessDate) {
        String baseName = "corrections-" + businessDate;
        Path finalFile = outputDir.resolve(baseName + ".csv");
        Path tempFile  = outputDir.resolve(baseName + ".csv.tmp");
        try {
            StringBuilder content = new StringBuilder(128);
            if (Files.exists(finalFile)) {
                content.append(Files.readString(finalFile, StandardCharsets.UTF_8));
            } else {
                content.append("fillId,fillPrice,fillQty\n");
            }
            content.append(event.fillSeqNo()).append(',')
                   .append(event.fillPrice()).append(',')
                   .append(event.fillQuantity()).append('\n');
            Files.writeString(tempFile, content, StandardCharsets.UTF_8);
            Files.move(tempFile, finalFile, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
            log.info("Corrections file updated: {}", finalFile);
        } catch (IOException e) {
            log.error("Failed to write corrections file for {}: {}", businessDate, e.getMessage());
        }
    }

    private void writeSettlementFileAtomic(final LocalDate businessDate, final List<SettlementRecord> records) {
        Path tempFile = outputDir.resolve(settlementFileName(businessDate) + ".tmp");
        Path finalFile = settlementFilePath(businessDate);
        try {
            try (OutputStream out = Files.newOutputStream(tempFile)) {
                format.write(records, out);
            }
            Files.move(tempFile, finalFile, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
            log.info("Settlement file written atomically: {}", finalFile);
        } catch (IOException e) {
            log.error("Failed to write settlement file for {}: {}", businessDate, e.getMessage());
        }
    }

    private Path settlementFilePath(final LocalDate businessDate) {
        return outputDir.resolve(settlementFileName(businessDate) + "." + format.fileExtension());
    }

    private String settlementFileName(final LocalDate businessDate) {
        return "settlement-" + businessDate;
    }
}
