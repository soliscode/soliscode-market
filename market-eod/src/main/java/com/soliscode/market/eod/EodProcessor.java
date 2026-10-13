package com.soliscode.market.eod;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.RealTime;

/// Reads a business date's events from the settlement event source, accumulates its fills,
/// busts and corrections, and writes the settlement file atomically.
///
/// **Which events are a date's** (T-0246). They start after the cut of the date before it and
/// end at its own cut ([EodWatermark]). A date with no cut yet is read to the end of the source
/// (or to the `EOD_CUT` position, when the caller has one), and the position reached is committed
/// as its cut before the file is written. A run that is interrupted after that and started again
/// therefore reads the same events and writes the same file, whatever has traded since.
///
/// A bust or a correction counts only against a fill of the same date: one for a fill settled
/// on an earlier date is not taken out of this date's positions (Rule EOD-9 covers it).
///
/// **The file.** `settlement_{businessDate}_{shardId}.{extension}` (Rule EOD-6), written through
/// a temporary file. A date is settled if that file exists: a file under the name used before
/// T-0252 (`settlement-{businessDate}`) is not looked for.
///
/// **Settlement date.** Each record's settlement date is its instrument's lag, in business days
/// of the venue's calendar, after the business date.
///
/// Thread safety: [#run] is serialised.
public class EodProcessor {

    /// The settlement lag of an instrument that configures none (T+2).
    public static final int DEFAULT_LAG_DAYS = 2;

    private static final Logger log = LoggerFactory.getLogger(EodProcessor.class);

    private final EodEventSource eventSource;
    private final EodWatermark watermark;
    private final SettlementPositionAccumulator accumulator;
    private final SettlementFormat format;
    private final Path outputDir;
    private final EodMetrics metrics;
    private final BusinessCalendar calendar;
    private final IntUnaryOperator settlementLagDays;
    private final IntFunction<String> symbols;
    private final int shardId;
    /// The fills counted in the run under way, by [FillEvent#seqNo()].
    private final Set<Long> counted = new HashSet<>();

    private volatile @Nullable LocalDate lastSettledDate;

    /// Creates a new EOD processor on a Monday-to-Friday calendar, with a lag of two business
    /// days for every instrument and no symbols.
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
        this(eventSourceArg, watermarkArg, accumulatorArg, formatArg, outputDirArg, metricsArg,
                new BusinessCalendar(), instrumentId -> DEFAULT_LAG_DAYS, instrumentId -> "");
    }

    /// Creates a new EOD processor.
    ///
    /// @param eventSourceArg source of fill, bust, correction, and cut events
    /// @param watermarkArg the settlement cuts
    /// @param accumulatorArg position accumulator for building settlement records
    /// @param formatArg output format for settlement files
    /// @param outputDirArg directory for settlement file output
    /// @param metricsArg EOD metrics counters
    /// @param calendarArg the business calendar settlement dates are counted on
    /// @param settlementLagDaysArg an instrument's settlement lag, in business days
    /// @param symbolsArg an instrument's symbol
    public EodProcessor(
            final EodEventSource eventSourceArg,
            final EodWatermark watermarkArg,
            final SettlementPositionAccumulator accumulatorArg,
            final SettlementFormat formatArg,
            final Path outputDirArg,
            final EodMetrics metricsArg,
            final BusinessCalendar calendarArg,
            final IntUnaryOperator settlementLagDaysArg,
            final IntFunction<String> symbolsArg) {
        this(eventSourceArg, watermarkArg, accumulatorArg, formatArg, outputDirArg, metricsArg, calendarArg,
                settlementLagDaysArg, symbolsArg, 0);
    }

    /// Creates a new EOD processor for one matching shard.
    ///
    /// @param eventSourceArg source of fill, bust, correction, and cut events
    /// @param watermarkArg the settlement cuts
    /// @param accumulatorArg position accumulator for building settlement records
    /// @param formatArg output format for settlement files
    /// @param outputDirArg directory for settlement file output
    /// @param metricsArg EOD metrics counters
    /// @param calendarArg the business calendar settlement dates are counted on
    /// @param settlementLagDaysArg an instrument's settlement lag, in business days
    /// @param symbolsArg an instrument's symbol
    /// @param shardIdArg the matching shard, which is part of the settlement file's name
    public EodProcessor(
            final EodEventSource eventSourceArg,
            final EodWatermark watermarkArg,
            final SettlementPositionAccumulator accumulatorArg,
            final SettlementFormat formatArg,
            final Path outputDirArg,
            final EodMetrics metricsArg,
            final BusinessCalendar calendarArg,
            final IntUnaryOperator settlementLagDaysArg,
            final IntFunction<String> symbolsArg,
            final int shardIdArg) {
        this.eventSource = eventSourceArg;
        this.watermark = watermarkArg;
        this.accumulator = accumulatorArg;
        this.format = formatArg;
        this.outputDir = outputDirArg;
        this.metrics = metricsArg;
        this.calendar = calendarArg;
        this.settlementLagDays = settlementLagDaysArg;
        this.symbols = symbolsArg;
        this.shardId = shardIdArg;
    }

    /// Settles `businessDate`: reads its events, commits its cut, writes its settlement file.
    /// Does nothing if the file is already there.
    ///
    /// @param cutSeqNo the position of the `EOD_CUT` marker in the event source, or 0 when there
    ///        is none: the date then ends at the last event the source holds now
    /// @param businessDate the business date being settled
    /// @throws UncheckedIOException if the cut or the settlement file cannot be written; the run
    ///         can be started again and writes the file the first run would have
    public synchronized void run(final long cutSeqNo, final LocalDate businessDate) {
        long startMs = RealTime.millis();
        log.info("EOD_PROCESSOR_STARTED: date={} cutSeqNo={}", businessDate, cutSeqNo);

        // Check for existing settlement file (idempotency)
        Path settlementFile = settlementFilePath(businessDate);
        if (Files.exists(settlementFile)) {
            log.info("Settlement file already exists for {}: skipping accumulation", businessDate);
            return;
        }

        long start = watermark.positionBefore(businessDate);
        long committedCut = watermark.lastCommittedPosition(businessDate);
        long limit = committedCut >= 0 ? committedCut : cutSeqNo > 0 ? cutSeqNo : Long.MAX_VALUE;

        accumulator.reset();
        counted.clear();

        eventSource.seekTo(start);
        while (eventSource.hasNext(limit)) {
            Object event = eventSource.next();
            if (event instanceof FillEvent fill) {
                accumulator.accumulateFill(fill);
                counted.add(fill.seqNo());
                metrics.incrementFillsAccumulated();
            } else if (event instanceof BustEvent bust) {
                if (counted.contains(bust.fillSeqNo())) {
                    accumulator.applyBust(bust);
                    metrics.incrementBustsApplied();
                } else {
                    log.warn("Bust of fill {} is not for a fill of {}: not applied to its settlement",
                            bust.fillSeqNo(), businessDate);
                }
            } else if (event instanceof CorrectionEvent correction) {
                if (counted.contains(correction.fillSeqNo())) {
                    accumulator.applyCorrection(correction);
                    metrics.incrementCorrectionsApplied();
                } else {
                    log.warn("Correction of fill {} is not for a fill of {}: not applied to its settlement",
                            correction.fillSeqNo(), businessDate);
                }
            } else if (event instanceof EodCutEvent cut) {
                log.info("EOD_CUT marker reached: seqNo={}", cut.seqNo());
                break;
            }
        }
        counted.clear();

        // The cut goes on record before the file: a rerun reads exactly these events again.
        if (committedCut < 0) {
            long cut = Math.max(start, eventSource.currentPosition());
            watermark.writeAtomic(businessDate, cut);
            log.info("EOD_PROCESSOR_CUT: date={} events after position {} up to {}", businessDate, start, cut);
        }

        List<SettlementRecord> records = accumulator.buildRecords(businessDate,
                instrumentId -> calendar.settlementDate(businessDate, settlementLagDays.applyAsInt(instrumentId)),
                symbols);

        writeSettlementFileAtomic(businessDate, records);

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
            Files.createDirectories(outputDir);
            try (OutputStream out = Files.newOutputStream(tempFile)) {
                format.write(records, out);
            }
            Files.move(tempFile, finalFile, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
            log.info("Settlement file written atomically: {}", finalFile);
        } catch (IOException e) {
            // Not swallowed: the end-of-day run must not record a date as done without its file.
            log.error("eod.run.failed: settlement file for {} not written: {}", businessDate, e.getMessage());
            throw new UncheckedIOException("Failed to write settlement file for " + businessDate, e);
        }
    }

    private Path settlementFilePath(final LocalDate businessDate) {
        return outputDir.resolve(settlementFileName(businessDate) + "." + format.fileExtension());
    }

    private String settlementFileName(final LocalDate businessDate) {
        return "settlement_" + businessDate + "_" + shardId;
    }
}
