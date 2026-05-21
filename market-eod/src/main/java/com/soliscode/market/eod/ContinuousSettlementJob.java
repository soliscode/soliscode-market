package com.soliscode.market.eod;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BustEvent;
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
/// Thread safety: single-threaded; managed by market-app's EodConfiguration.
public class ContinuousSettlementJob {

    private static final Logger log = LoggerFactory.getLogger(ContinuousSettlementJob.class);

    private final EodEventSource eventSource;
    private final SettlementPositionAccumulator accumulator;
    private final SettlementFormat format;
    private final BusinessCalendar calendar;
    private final Path outputDir;
    private final Map<Integer, Integer> instrumentSettlementLagDays;  // instrumentId → T+N
    private final EodMetrics metrics;

    /// Creates a new continuous settlement job.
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
        this.eventSource = eventSourceArg;
        this.accumulator = accumulatorArg;
        this.format = formatArg;
        this.calendar = calendarArg;
        this.outputDir = outputDirArg;
        this.instrumentSettlementLagDays = instrumentSettlementLagDaysArg;
        this.metrics = metricsArg;
    }

    /// Scans all fill records with unsettled status; computes settlementDate per fill;
    /// includes fills maturing today; defers future fills; excludes busted fills;
    /// writes settlement file atomically.
    ///
    /// @param today the current business date (settlement target)
    public void run(final LocalDate today) {
        log.info("CONTINUOUS_SETTLEMENT_STARTED: settlementDate={}", today);
        accumulator.reset();

        eventSource.seekTo(0);
        while (eventSource.hasNext(Long.MAX_VALUE)) {
            Object event = eventSource.next();
            if (event instanceof FillEvent fill) {
                int lagDays = instrumentSettlementLagDays.getOrDefault(fill.instrumentId(), 2);
                LocalDate executionDate = parseDate(fill.executionDateYYYYMMDD());
                LocalDate settlementDate = calendar.settlementDate(executionDate, lagDays);
                if (!settlementDate.isAfter(today)) {
                    accumulator.accumulateFill(fill);
                    metrics.incrementFillsAccumulated();
                }
            } else if (event instanceof BustEvent bust) {
                accumulator.applyBust(bust);
                metrics.incrementBustsApplied();
            } else if (event instanceof EodCutEvent) {
                // End of today's events — stop scanning
                break;
            }
        }

        List<SettlementRecord> records = accumulator.buildRecords(today, today);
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
