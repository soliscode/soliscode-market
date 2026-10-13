package com.soliscode.market.eod;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;

/// Independent scheduled job that runs at market.eod.continuous-settlement-time.
///
/// Scans fill records whose computed settlementDate (= executionDate + settlementLagDays,
/// adjusted for business calendar) equals today, and produces a rolling settlement file
/// using the same atomic-write and pluggable-format pipeline as EodProcessor. Does not
/// depend on EOD_CUT trigger.
///
/// A fill matures on its settlement date and on no other day (Rule EOD-12): the file of a day
/// holds the fills that mature that day, less those busted and as corrected. A bust or a
/// correction of a fill that does not mature that day leaves the file alone.
///
/// Thread safety: [#run] is serialised.
public class ContinuousSettlementJob {

    private static final Logger log = LoggerFactory.getLogger(ContinuousSettlementJob.class);

    private final EodEventSource eventSource;
    private final SettlementPositionAccumulator accumulator;
    private final SettlementFormat format;
    private final BusinessCalendar calendar;
    private final Path outputDir;
    private final Map<Integer, Integer> instrumentSettlementLagDays;  // instrumentId → T+N
    private final EodMetrics metrics;
    private final IntFunction<String> symbols;
    /// The fills counted in the scan under way, by [FillEvent#seqNo()].
    private final Set<Long> counted = new HashSet<>();

    /// Creates a new continuous settlement job that writes no symbols.
    ///
    /// @param eventSourceArg source of fill, bust, and cut events
    /// @param accumulatorArg position accumulator for building settlement records
    /// @param formatArg output format for settlement files
    /// @param calendarArg business calendar for settlement date computation
    /// @param outputDirArg directory for settlement file output
    /// @param instrumentSettlementLagDaysArg per-instrument T+N lag map
    /// @param metricsArg EOD metrics counters
    public ContinuousSettlementJob(
            final EodEventSource eventSourceArg,
            final SettlementPositionAccumulator accumulatorArg,
            final SettlementFormat formatArg,
            final BusinessCalendar calendarArg,
            final Path outputDirArg,
            final Map<Integer, Integer> instrumentSettlementLagDaysArg,
            final EodMetrics metricsArg) {
        this(eventSourceArg, accumulatorArg, formatArg, calendarArg, outputDirArg,
                instrumentSettlementLagDaysArg, metricsArg, instrumentId -> "");
    }

    /// Creates a new continuous settlement job.
    ///
    /// @param eventSourceArg source of fill, bust, and cut events
    /// @param accumulatorArg position accumulator for building settlement records
    /// @param formatArg output format for settlement files
    /// @param calendarArg business calendar for settlement date computation
    /// @param outputDirArg directory for settlement file output
    /// @param instrumentSettlementLagDaysArg per-instrument T+N lag map
    /// @param metricsArg EOD metrics counters
    /// @param symbolsArg an instrument's symbol
    public ContinuousSettlementJob(
            final EodEventSource eventSourceArg,
            final SettlementPositionAccumulator accumulatorArg,
            final SettlementFormat formatArg,
            final BusinessCalendar calendarArg,
            final Path outputDirArg,
            final Map<Integer, Integer> instrumentSettlementLagDaysArg,
            final EodMetrics metricsArg,
            final IntFunction<String> symbolsArg) {
        this.eventSource = eventSourceArg;
        this.accumulator = accumulatorArg;
        this.format = formatArg;
        this.calendar = calendarArg;
        this.outputDir = outputDirArg;
        this.instrumentSettlementLagDays = instrumentSettlementLagDaysArg;
        this.metrics = metricsArg;
        this.symbols = symbolsArg;
    }

    /// Scans the fills from the start of the event source, computes each one's settlement date,
    /// and writes the file of those that mature today, atomically.
    ///
    /// @param today the current business date (settlement target)
    public synchronized void run(final LocalDate today) {
        log.info("CONTINUOUS_SETTLEMENT_STARTED: settlementDate={}", today);
        accumulator.reset();
        counted.clear();

        eventSource.seekTo(0);
        while (eventSource.hasNext(Long.MAX_VALUE)) {
            Object event = eventSource.next();
            if (event instanceof FillEvent fill) {
                int lagDays = instrumentSettlementLagDays.getOrDefault(fill.instrumentId(),
                        EodProcessor.DEFAULT_LAG_DAYS);
                LocalDate executionDate = parseDate(fill.executionDateYYYYMMDD());
                LocalDate settlementDate = calendar.settlementDate(executionDate, lagDays);
                if (settlementDate.equals(today)) {
                    accumulator.accumulateFill(fill);
                    counted.add(fill.seqNo());
                    metrics.incrementFillsAccumulated();
                }
            } else if (event instanceof BustEvent bust) {
                if (counted.contains(bust.fillSeqNo())) {
                    accumulator.applyBust(bust);
                    metrics.incrementBustsApplied();
                }
            } else if (event instanceof CorrectionEvent correction) {
                if (counted.contains(correction.fillSeqNo())) {
                    accumulator.applyCorrection(correction);
                    metrics.incrementCorrectionsApplied();
                }
            } else if (event instanceof EodCutEvent) {
                // End of today's events — stop scanning
                break;
            }
        }
        counted.clear();

        List<SettlementRecord> records = accumulator.buildRecords(today, instrumentId -> today, symbols);
        writeSettlementFileAtomic(today, records);

        log.info("CONTINUOUS_SETTLEMENT_COMPLETE: settlementDate={} records={}", today, records.size());
    }

    private void writeSettlementFileAtomic(final LocalDate settlementDate, final List<SettlementRecord> records) {
        String baseName = "continuous-settlement-" + settlementDate;
        Path tempFile = outputDir.resolve(baseName + ".tmp");
        Path finalFile = outputDir.resolve(baseName + "." + format.fileExtension());
        try {
            try (OutputStream out = Files.newOutputStream(tempFile)) {
                format.write(records, out);
            }
            Files.move(tempFile, finalFile, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("Failed to write continuous settlement file for {}: {}",
                      settlementDate, e.getMessage());
        }
    }

    private LocalDate parseDate(final long yyyymmdd) {
        int year  = (int)(yyyymmdd / 10000);
        int month = (int)((yyyymmdd / 100) % 100);
        int day   = (int)(yyyymmdd % 100);
        return LocalDate.of(year, month, day);
    }
}
