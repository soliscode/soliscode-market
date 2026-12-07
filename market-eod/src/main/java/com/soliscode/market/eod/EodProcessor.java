/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
import java.util.function.LongConsumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.PriceScale;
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
/// **Settlement modes** (T-0253, Rules EOD-5 and EOD-13). An instrument
/// is settled `EOD_BATCH` (the default) or `CONTINUOUS`. A date's file holds:
///
///   - the fills of its `EOD_BATCH` instruments traded that date, each with its instrument's
///     settlement date (the date plus the instrument's lag, in business days);
///   - the fills of its `CONTINUOUS` instruments that mature that date (their trade date plus
///     the lag is that date), whatever date they traded on, with that date as settlement date.
///
/// So each fill is in exactly one file. A `CONTINUOUS` fill's trade date is the date of the cut
/// that closed it out, as for any fill; its busts and corrections, up to this date's cut, are
/// applied with it.
///
/// **The file.** `settlement_{businessDate}_{shardId}.{extension}` (Rule EOD-6), written through
/// a temporary file. A date is settled if that file exists: a file under the name used before
/// T-0252 (`settlement-{businessDate}`) is not looked for.
///
/// **Settlement date.** Each record's settlement date is its instrument's lag, in business days
/// of the venue's calendar, after the business date.
///
/// **Sources** (T-0307, ADR 049). A processor reads one or more sources into one file: matching's
/// fills (source 0, from the constructor) and, where RFQ runs, the RFQ trades ([#addSource]). Each
/// source has its own cuts (its own watermark) and markers, and its own release; a date's file holds
/// every source's events of that date, each source read from its own position before the date to
/// its own cut. Every source's cut is committed before the file is written, so a run interrupted
/// between two commits reads the committed one again and the other to its marker.
///
/// Thread safety: [#run] is serialised.
public class EodProcessor {

    /// The settlement lag of an instrument that configures none (T+2).
    public static final int DEFAULT_LAG_DAYS = 2;

    private static final Logger LOG = LoggerFactory.getLogger(EodProcessor.class);

    /// T-0307: the sources, matching's first.
    private final List<Source> sources = new ArrayList<>();
    private final SettlementPositionAccumulator accumulator;
    private final SettlementFormat format;
    private final Path outputDir;
    private final EodMetrics metrics;
    private final BusinessCalendar calendar;
    private final IntUnaryOperator settlementLagDays;
    private final IntFunction<String> symbols;
    private final int shardId;
    /// T-0253: whether an instrument, by id, is settled `CONTINUOUS`.
    private final IntPredicate continuous;
    /// T-0253: whether any instrument is; without one the continuous pass is skipped.
    private final boolean hasContinuousInstruments;
    /// The fills counted in the run under way, by [FillEvent#seqNo()].
    private final Set<Long> counted = new HashSet<>();
    /// T-0253: the CONTINUOUS instruments' fills of the date's own events, left to the continuous
    /// pass, so that their busts and corrections are not reported as strays.
    private final Set<Long> continuousFills = new HashSet<>();
    /// T-0271: the longest settlement lag of the continuously settled instruments, in business days.
    private int maxContinuousLagDays;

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
        this(eventSourceArg, watermarkArg, accumulatorArg, formatArg, outputDirArg, metricsArg, calendarArg,
                settlementLagDaysArg, symbolsArg, shardIdArg, Set.of());
    }

    /// Creates a new EOD processor with instruments of both settlement modes (T-0253).
    ///
    /// @param eventSourceArg source of fill, bust, and cut events
    /// @param watermarkArg the settlement cuts
    /// @param accumulatorArg position accumulator for building settlement records
    /// @param formatArg output format for settlement files
    /// @param outputDirArg directory for settlement file output
    /// @param metricsArg EOD metrics counters
    /// @param calendarArg the business calendar settlement dates are counted on
    /// @param settlementLagDaysArg an instrument's settlement lag, in business days
    /// @param symbolsArg an instrument's symbol
    /// @param shardIdArg the matching shard, which is part of the settlement file's name
    /// @param continuousInstrumentsArg the instruments, by id, settled `CONTINUOUS`; the others are
    ///        settled `EOD_BATCH`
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
            final int shardIdArg,
            final Set<Integer> continuousInstrumentsArg) {
        final Set<Integer> continuousIds = Set.copyOf(continuousInstrumentsArg);
        this.continuous = continuousIds::contains;
        this.hasContinuousInstruments = !continuousIds.isEmpty();
        this.sources.add(new Source(eventSourceArg, watermarkArg));
        this.accumulator = accumulatorArg;
        this.format = formatArg;
        this.outputDir = outputDirArg;
        this.metrics = metricsArg;
        this.calendar = calendarArg;
        this.settlementLagDays = settlementLagDaysArg;
        this.symbols = symbolsArg;
        this.shardId = shardIdArg;
    }

    /// T-0247: the recorded cut of a business date.
    ///
    /// @param businessDate the business date
    /// @return its cut's position, or -1 if none is recorded
    public long committedCut(final LocalDate businessDate) {
        return committedCut(0, businessDate);
    }

    /// T-0307: the recorded cut of a business date in one source.
    ///
    /// @param source the source's index (0, matching's; then in the order added)
    /// @param businessDate the business date
    /// @return its cut's position, or -1 if none is recorded
    public long committedCut(final int source, final LocalDate businessDate) {
        return sources.get(source).watermark.lastCommittedPosition(businessDate);
    }

    /// T-0307 (ADR 049): adds a source whose events go in the same files: the RFQ trades and their
    /// `EOD_CUT` markers. Before the first run.
    ///
    /// @param events the source's events
    /// @param cuts its own cuts
    /// @return the source's index
    public int addSource(final EodEventSource events, final EodWatermark cuts) {
        Source added = new Source(events, cuts);
        sources.add(added);
        return sources.size() - 1;
    }

    /// T-0307: how many sources the processor reads.
    ///
    /// @return the count, 1 or more
    public int sourceCount() {
        return sources.size();
    }

    /// T-0247: the position a business date's events start after: the cut of the latest date
    /// before it.
    ///
    /// @param businessDate the business date
    /// @return the position
    public long positionBefore(final LocalDate businessDate) {
        return positionBefore(0, businessDate);
    }

    /// T-0307: the position a business date's events start after in one source.
    ///
    /// @param source the source's index
    /// @param businessDate the business date
    /// @return the position
    public long positionBefore(final int source, final LocalDate businessDate) {
        return sources.get(source).watermark.positionBefore(businessDate);
    }

    /// Settles `businessDate`: reads its events, commits its cut, writes its settlement file.
    /// Does nothing if the file is already there.
    ///
    /// @param cutSeqNo the position of the date's `EOD_CUT` marker in the event source
    ///        ([EodController], T-0247), or 0 for none: the date then ends at the last event the
    ///        source holds now
    /// @param businessDate the business date being settled
    /// @throws UncheckedIOException if the cut or the settlement file cannot be written; the run
    ///         can be started again and writes the file the first run would have
    public synchronized void run(final long cutSeqNo, final LocalDate businessDate) {
        long[] cuts = new long[sources.size()];
        cuts[0] = cutSeqNo;
        run(cuts, businessDate);
    }

    /// T-0307: settles `businessDate` from every source: reads each source's events of the date,
    /// commits each source's cut, writes the settlement file once. Does nothing if the file is
    /// already there.
    ///
    /// @param cutSeqNos each source's `EOD_CUT` position, by index, or 0 for none (the date then ends
    ///        at the first marker of the date in that source, or its last event)
    /// @param businessDate the business date being settled
    /// @throws UncheckedIOException if a cut or the settlement file cannot be written; the run can be
    ///         started again and writes the file the first run would have
    public synchronized void run(final long[] cutSeqNos, final LocalDate businessDate) {
        long startMs = RealTime.millis();
        LOG.info("EOD_PROCESSOR_STARTED: date={} cutSeqNos={}", businessDate, Arrays.toString(cutSeqNos));

        // Check for existing settlement file (idempotency)
        Path settlementFile = settlementFilePath(businessDate);
        if (Files.exists(settlementFile)) {
            LOG.info("Settlement file already exists for {}: skipping accumulation", businessDate);
            return;
        }

        accumulator.reset();
        long[] committedCuts = new long[sources.size()];
        for (int i = 0; i < sources.size(); i++) {
            long cutSeqNo = i < cutSeqNos.length ? cutSeqNos[i] : 0L;
            committedCuts[i] = accumulateDate(sources.get(i), cutSeqNo, businessDate);
        }

        // T-0253: the CONTINUOUS instruments' fills that mature today, from whatever date.
        long[] releasable = new long[sources.size()];
        for (int i = 0; i < sources.size(); i++) {
            Source source = sources.get(i);
            accumulateMaturing(source, businessDate, committedCuts[i]);
            releasable[i] = releasable(source, businessDate, committedCuts[i]);
        }

        List<SettlementRecord> records = accumulator.buildRecords(businessDate,
                instrumentId -> continuous.test(instrumentId) ? businessDate
                        : calendar.settlementDate(businessDate, settlementLagDays.applyAsInt(instrumentId)),
                symbols);

        writeSettlementFileAtomic(businessDate, records);

        this.lastSettledDate = businessDate;
        for (int i = 0; i < sources.size(); i++) {
            Source source = sources.get(i);
            final LongConsumer release = source.release;
            if (release != null && releasable[i] > source.released) {
                source.released = releasable[i];
                release.accept(releasable[i]);
            }
        }

        long durationMs = RealTime.millis() - startMs;
        metrics.incrementSettlementFilesWritten();
        metrics.recordProcessingDurationMs(durationMs);
        LOG.info("EOD_PROCESSOR_COMPLETE: date={} records={} durationMs={}",
                 businessDate, records.size(), durationMs);
    }

    /// Reads one source's events of a date into the accumulator and commits its cut; returns the cut.
    private long accumulateDate(final Source source, final long cutSeqNo, final LocalDate businessDate) {
        final EodEventSource eventSource = source.events;
        final EodWatermark watermark = source.watermark;
        long start = Math.max(watermark.positionBefore(businessDate), watermark.floor());
        long committedCut = watermark.lastCommittedPosition(businessDate);
        long limit = committedCut >= 0 ? committedCut : cutSeqNo > 0 ? cutSeqNo : Long.MAX_VALUE;

        counted.clear();
        eventSource.seekTo(start);
        while (eventSource.hasNext(limit)) {
            if (onDateEvent(eventSource.next(), cutSeqNo, businessDate)) {
                break;
            }
        }
        counted.clear();
        continuousFills.clear();

        // The cut goes on record before the file: a rerun reads exactly these events again.
        long cut = committedCut >= 0 ? committedCut : Math.max(start, eventSource.currentPosition());
        if (committedCut < 0) {
            watermark.writeAtomic(businessDate, cut);
            LOG.info("EOD_PROCESSOR_CUT: date={} events after position {} up to {}", businessDate, start, cut);
        }
        return cut;
    }

    /// One event of [#accumulateDate]; returns whether it is the cut that ends the date.
    private boolean onDateEvent(final @Nullable Object event, final long cutSeqNo, final LocalDate businessDate) {
        if (event instanceof FillEvent fill) {
            if (continuous.test(fill.instrumentId())) {
                // Settled on the date it matures: the continuous pass below.
                continuousFills.add(fill.seqNo());
                return false;
            }
            accumulator.accumulateFill(fill);
            counted.add(fill.seqNo());
            metrics.incrementFillsAccumulated();
        } else if (event instanceof BustEvent bust) {
            applyDateBust(bust, businessDate);
        } else if (event instanceof CorrectionEvent correction) {
            applyDateCorrection(correction, businessDate);
        } else if (event instanceof EodCutEvent cut) {
            // T-0247: given the cut's position (EodController), the date ends there: with several
            // shards that is the last shard's marker, not the first. Without it, the first marker
            // of this date or a later one ends it; one of an earlier date is one a run sent again
            // after that date had been cut.
            if (cutSeqNo <= 0 && cut.businessDateYYYYMMDD() >= yyyymmdd(businessDate)) {
                LOG.info("EOD_CUT marker reached: businessDate={} seqNo={}", cut.businessDateYYYYMMDD(),
                        cut.seqNo());
                return true;
            }
        }
        return false;
    }

    private void applyDateBust(final BustEvent bust, final LocalDate businessDate) {
        if (counted.contains(bust.fillSeqNo())) {
            accumulator.applyBust(bust);
            metrics.incrementBustsApplied();
        } else if (!continuousFills.contains(bust.fillSeqNo())) {
            LOG.warn("Bust of fill {} is not for a fill of {}: not applied to its settlement",
                    bust.fillSeqNo(), businessDate);
        }
    }

    private void applyDateCorrection(final CorrectionEvent correction, final LocalDate businessDate) {
        if (counted.contains(correction.fillSeqNo())) {
            accumulator.applyCorrection(correction);
            metrics.incrementCorrectionsApplied();
        } else if (!continuousFills.contains(correction.fillSeqNo())) {
            LOG.warn("Correction of fill {} is not for a fill of {}: not applied to its settlement",
                    correction.fillSeqNo(), businessDate);
        }
    }

    /// T-0271: what the event source may let go of. After each run it is told the position at and
    /// before which no event is read again: the cut of the latest settled date whose fills have
    /// all matured, the longest settlement lag of the continuously settled instruments
    /// (`maxLagDays`) after it; with none of those, the run's own cut. A source that holds the
    /// events in memory frees them.
    ///
    /// @param listener told the position
    /// @param maxLagDays the longest settlement lag, in business days, of the continuously settled
    ///        instruments
    public void onRelease(final LongConsumer listener, final int maxLagDays) {
        onRelease(0, listener);
        this.maxContinuousLagDays = maxLagDays;
    }

    /// T-0307: the release listener of one source ([#onRelease(LongConsumer, int)] sets source 0's).
    ///
    /// @param source the source's index
    /// @param listener told the position at and before which that source's events are not read again
    public void onRelease(final int source, final LongConsumer listener) {
        sources.get(source).release = listener;
    }

    /// T-0271: the position at and before which no event is read again, after settling `businessDate`.
    private long releasable(final Source source, final LocalDate businessDate, final long cut) {
        if (!hasContinuousInstruments) {
            return cut;
        }
        long position = source.watermark.floor();
        for (final Map.Entry<LocalDate, Long> entry : source.watermark.committed().entrySet()) {
            if (entry.getKey().isAfter(businessDate)
                    || calendar.settlementDate(entry.getKey(), maxContinuousLagDays).isAfter(businessDate)) {
                break;
            }
            position = entry.getValue();
        }
        return position;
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
            LOG.debug("handlePostSnapshotBust: settlement file absent for {} — skipping", businessDate);
            return;
        }
        LOG.warn("Post-settlement bust detected: fillId={} fillPrice={} fillQty={} date={}",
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
            content.append(event.fillSeqNo()).append(',');
            // T-0290 (ADR 046): the price as a decimal, without the scale implied.
            PriceScale.appendTo(content, event.fillPrice()).append(',')
                   .append(event.fillQuantity()).append('\n');
            Files.writeString(tempFile, content, StandardCharsets.UTF_8);
            Files.move(tempFile, finalFile, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
            LOG.info("Corrections file updated: {}", finalFile);
        } catch (final IOException e) {
            LOG.error("Failed to write corrections file for {}: {}", businessDate, e.getMessage());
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
            LOG.info("Settlement file written atomically: {}", finalFile);
        } catch (final IOException e) {
            // Not swallowed: the end-of-day run must not record a date as done without its file.
            LOG.error("eod.run.failed: settlement file for {} not written: {}", businessDate, e.getMessage());
            throw new UncheckedIOException("Failed to write settlement file for " + businessDate, e);
        }
    }

    /// T-0253 (Rule EOD-12): adds the fills of the `CONTINUOUS` instruments that mature on
    /// `businessDate`: their trade date plus their lag, in business days, is that date (or a date
    /// after the last one settled, when dates in between had no run). Reads the
    /// source from its start to the date's cut: a fill traded on an earlier date may mature
    /// today. A fill's trade date is the date of the first committed cut at or after it: today's
    /// cut is committed before this runs ([TradeDates]). The busts and corrections of those
    /// fills, up to the cut, are applied.
    private void accumulateMaturing(final Source source, final LocalDate businessDate, final long cut) {
        if (!hasContinuousInstruments) {
            return;
        }
        final EodEventSource eventSource = source.events;
        final EodWatermark watermark = source.watermark;
        final TradeDates tradeDates = TradeDates.of(watermark.committed(), businessDate);
        // A date with no end-of-day run (missed, and not the one caught up at start-up) has no
        // file: its maturing fills go in the next one, so that none is left out.
        final LocalDate previous = watermark.committed().lowerKey(businessDate);
        // T-0271: from what is still needed, not from the start of the venue's run.
        eventSource.seekTo(Math.max(source.released, watermark.floor()));
        while (eventSource.hasNext(cut)) {
            Object event = eventSource.next();
            if (event instanceof FillEvent fill) {
                if (!continuous.test(fill.instrumentId())) {
                    continue;
                }
                LocalDate traded = tradeDates.dateOf(eventSource.currentPosition());
                LocalDate matures = calendar.settlementDate(traded, settlementLagDays.applyAsInt(fill.instrumentId()));
                if (!matures.isAfter(businessDate) && (previous == null || matures.isAfter(previous))) {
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
            }
        }
        counted.clear();
    }

    /// T-0307: one source of the settlement events, with its own cuts and release.
    private static final class Source {
        private final EodEventSource events;
        private final EodWatermark watermark;
        private @Nullable LongConsumer release;
        /// T-0271: no event at or before this position is read again.
        private long released;

        Source(final EodEventSource eventsArg, final EodWatermark watermarkArg) {
            this.events = eventsArg;
            this.watermark = watermarkArg;
            this.released = watermarkArg.floor();
        }
    }

    /// T-0523 (ADR 061, section 3): whether a business date is settled: its settlement file is in the output
    /// directory, or an in-memory source has let go of its records after the date's cut. The files are
    /// settlement's record of what is settled: a file moved out has its date settled again, where the records
    /// are still held.
    ///
    /// @param businessDate the date
    /// @return `true` if its file exists
    public boolean isSettled(final LocalDate businessDate) {
        if (Files.exists(settlementFilePath(businessDate))) {
            return true;
        }
        // Codex's branch review: a date whose records an in-memory source let go after its cut was settled
        // once, and cannot be settled again (a file moved out would be written again empty): it counts as
        // settled.
        for (final Source source : sources) {
            long cut = source.watermark.lastCommittedPosition(businessDate);
            if (source.release != null && cut >= 0L && source.released >= cut) {
                return true;
            }
        }
        return false;
    }

    private Path settlementFilePath(final LocalDate businessDate) {
        return outputDir.resolve(settlementFileName(businessDate) + "." + format.fileExtension());
    }

    private String settlementFileName(final LocalDate businessDate) {
        return "settlement_" + businessDate + "_" + shardId;
    }

    private static long yyyymmdd(final LocalDate date) {
        return date.getYear() * 10_000L + date.getMonthValue() * 100L + date.getDayOfMonth();
    }
}
