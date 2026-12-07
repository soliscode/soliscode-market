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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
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
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RealTime;

/// Reads a business date's events from the settlement event source, accumulates its fills,
/// busts and corrections, and writes the settlement file atomically.
///
/// **Which events are a date's** (T-0599, ADR 062 section 1). They start after the end of the trading day
/// before it and end at the day-end record that ends it, both found from the source's own day-end records
/// ([DayEnds]); nothing is saved. A run that is interrupted and started again reads the same events and writes
/// the same file, whatever has traded since.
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
/// **Sources** (T-0307, ADR 049; T-0599, ADR 062). A processor reads one or more sources into one file:
/// matching's fills (source 0, from the constructor; on a matching cluster one source for each shard, the
/// others added with [#addSource]) and, where RFQ runs, the RFQ trades ([#addSource]). Each source has its own
/// day-end records and its own release; a date's file holds every source's events of that date.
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
    /// @param dayEndsArg where the source's dates end
    /// @param accumulatorArg position accumulator for building settlement records
    /// @param formatArg output format for settlement files
    /// @param outputDirArg directory for settlement file output
    /// @param metricsArg EOD metrics counters
    public EodProcessor(
            final EodEventSource eventSourceArg,
            final DayEnds dayEndsArg,
            final SettlementPositionAccumulator accumulatorArg,
            final SettlementFormat formatArg,
            final Path outputDirArg,
            final EodMetrics metricsArg) {
        this(eventSourceArg, dayEndsArg, accumulatorArg, formatArg, outputDirArg, metricsArg,
                new BusinessCalendar(), instrumentId -> DEFAULT_LAG_DAYS, instrumentId -> "");
    }

    /// Creates a new EOD processor.
    ///
    /// @param eventSourceArg source of fill, bust, correction, and cut events
    /// @param dayEndsArg where the source's dates end
    /// @param accumulatorArg position accumulator for building settlement records
    /// @param formatArg output format for settlement files
    /// @param outputDirArg directory for settlement file output
    /// @param metricsArg EOD metrics counters
    /// @param calendarArg the business calendar settlement dates are counted on
    /// @param settlementLagDaysArg an instrument's settlement lag, in business days
    /// @param symbolsArg an instrument's symbol
    public EodProcessor(
            final EodEventSource eventSourceArg,
            final DayEnds dayEndsArg,
            final SettlementPositionAccumulator accumulatorArg,
            final SettlementFormat formatArg,
            final Path outputDirArg,
            final EodMetrics metricsArg,
            final BusinessCalendar calendarArg,
            final IntUnaryOperator settlementLagDaysArg,
            final IntFunction<String> symbolsArg) {
        this(eventSourceArg, dayEndsArg, accumulatorArg, formatArg, outputDirArg, metricsArg, calendarArg,
                settlementLagDaysArg, symbolsArg, 0);
    }

    /// Creates a new EOD processor for one matching shard.
    ///
    /// @param eventSourceArg source of fill, bust, correction, and cut events
    /// @param dayEndsArg where the source's dates end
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
            final DayEnds dayEndsArg,
            final SettlementPositionAccumulator accumulatorArg,
            final SettlementFormat formatArg,
            final Path outputDirArg,
            final EodMetrics metricsArg,
            final BusinessCalendar calendarArg,
            final IntUnaryOperator settlementLagDaysArg,
            final IntFunction<String> symbolsArg,
            final int shardIdArg) {
        this(eventSourceArg, dayEndsArg, accumulatorArg, formatArg, outputDirArg, metricsArg, calendarArg,
                settlementLagDaysArg, symbolsArg, shardIdArg, Set.of());
    }

    /// Creates a new EOD processor with instruments of both settlement modes (T-0253).
    ///
    /// @param eventSourceArg source of fill, bust, and cut events
    /// @param dayEndsArg where the source's dates end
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
            final DayEnds dayEndsArg,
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
        this.sources.add(new Source(eventSourceArg, dayEndsArg));
        this.accumulator = accumulatorArg;
        this.format = formatArg;
        this.outputDir = outputDirArg;
        this.metrics = metricsArg;
        this.calendar = calendarArg;
        this.settlementLagDays = settlementLagDaysArg;
        this.symbols = symbolsArg;
        this.shardId = shardIdArg;
    }

    /// T-0307 (ADR 049): adds a source whose events go in the same files: another matching shard's (T-0599), or
    /// the RFQ trades and their `EOD_CUT` markers. Before the first run.
    ///
    /// @param events the source's events
    /// @param dayEnds where its dates end
    /// @return the source's index
    public int addSource(final EodEventSource events, final DayEnds dayEnds) {
        Source added = new Source(events, dayEnds);
        sources.add(added);
        return sources.size() - 1;
    }

    /// T-0307: how many sources the processor reads.
    ///
    /// @return the count, 1 or more
    public int sourceCount() {
        return sources.size();
    }

    /// T-0599 (ADR 062): settles `businessDate` from every source: reads each source's events of the date, and
    /// the `CONTINUOUS` fills that mature on it, and writes the settlement file once. Does nothing if the file is
    /// already there.
    ///
    /// @param businessDate the business date being settled
    /// @param firstSettled the first date settlement settles (ADR 061, section 3): an earlier date bounds nothing
    /// @throws IllegalStateException if a source has no record that ends the date, or does not hold every record
    ///         the file needs (a recording that starts after them); nothing is written
    /// @throws UncheckedIOException if the settlement file cannot be written; the run can be started again and
    ///         writes the file the first run would have
    public synchronized void run(final LocalDate businessDate, final LocalDate firstSettled) {
        long startMs = RealTime.millis();
        LOG.info("EOD_PROCESSOR_STARTED: date={} firstSettled={}", businessDate, firstSettled);

        // Check for existing settlement file (idempotency)
        Path settlementFile = settlementFilePath(businessDate);
        if (Files.exists(settlementFile)) {
            LOG.info("Settlement file already exists for {}: skipping accumulation", businessDate);
            return;
        }

        long[] ends = new long[sources.size()];
        LocalDate lookback = lookback(businessDate);
        for (int i = 0; i < sources.size(); i++) {
            ends[i] = checkedEnd(i, businessDate, lookback, firstSettled);
        }
        accumulator.reset();
        for (int i = 0; i < sources.size(); i++) {
            accumulateDate(sources.get(i), ends[i], businessDate, firstSettled);
        }

        // T-0253: the CONTINUOUS instruments' fills that mature today, from whatever date.
        long[] releasable = new long[sources.size()];
        for (int i = 0; i < sources.size(); i++) {
            Source source = sources.get(i);
            accumulateMaturing(source, businessDate, ends[i]);
            releasable[i] = releasable(source, businessDate, ends[i]);
        }
        // Codex's branch review: a source that lets go as it reads (a shard's, reading its history at a start) may
        // have let go of records the date needs while they were read; checked again before anything is written.
        for (int i = 0; i < sources.size(); i++) {
            checkedEnd(i, businessDate, lookback, firstSettled);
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

    /// T-0599: a source's end of the date, once it holds every record the date's file needs.
    private long checkedEnd(final int index, final LocalDate businessDate, final LocalDate lookback,
            final LocalDate firstSettled) {
        DayEnds dayEnds = sources.get(index).dayEnds;
        long end = dayEnds.end(businessDate);
        if (end < 0L) {
            throw new IllegalStateException("no day-end record of source " + index + " ends " + businessDate);
        }
        long first = Math.max(dayEnds.firstPosition(), dayEnds.heldFrom());
        long needed = neededFrom(dayEnds, businessDate, lookback, firstSettled);
        if (first > 0L && needed < first) {
            throw new IllegalStateException("source " + index + " holds no record before position " + first
                    + ", and the file of " + businessDate + " needs the records after position " + needed
                    + ": the recording starts after them, or they were let go of");
        }
        return end;
    }

    /// T-0599 (ADR 062, section 1): the earliest trade date whose fills can be in the date's file: the date
    /// itself, or the longest `CONTINUOUS` lag before it. Not bounded by the first settled date: a fill dated
    /// before it can mature after it (Codex's second design pass).
    private LocalDate lookback(final LocalDate businessDate) {
        if (!hasContinuousInstruments || maxContinuousLagDays == 0) {
            return businessDate;
        }
        LocalDate date = businessDate;
        DayEndIndex days = new DayEndIndex(calendar);
        for (int i = 0; i < maxContinuousLagDays; i++) {
            LocalDate before = days.previousBusinessDay(date);
            if (before == null) {
                break;
            }
            date = before;
        }
        return date;
    }

    /// T-0599 (ADR 062, section 1): the position after which a source holds every record the date's file needs:
    /// the earlier of the date's own start and, with `CONTINUOUS` instruments, where the fills dated on its
    /// lookback begin (a fill's date is its first day-end record's, whatever the first settled date).
    private long neededFrom(final DayEnds dayEnds, final LocalDate businessDate, final LocalDate lookback,
            final LocalDate firstSettled) {
        long own = dayEnds.start(businessDate, firstSettled, latestFileBefore(businessDate));
        if (lookback.equals(businessDate)) {
            return own;
        }
        return Math.min(own, dayEnds.start(lookback, LocalDate.MIN, null));
    }

    /// Reads one source's events of a date into the accumulator.
    private void accumulateDate(final Source source, final long end, final LocalDate businessDate,
            final LocalDate firstSettled) {
        final EodEventSource eventSource = source.events;
        long start = source.dayEnds.start(businessDate, firstSettled, latestFileBefore(businessDate));
        counted.clear();
        eventSource.seekTo(start);
        while (eventSource.hasNext(end)) {
            onDateEvent(eventSource.next(), businessDate);
        }
        counted.clear();
        continuousFills.clear();
        LOG.info("EOD_PROCESSOR_RANGE: date={} events after position {} up to {}", businessDate, start, end);
    }

    /// One event of [#accumulateDate]; a day-end record counts for nothing here.
    private void onDateEvent(final @Nullable Object event, final LocalDate businessDate) {
        if (event instanceof FillEvent fill) {
            if (continuous.test(fill.instrumentId())) {
                // Settled on the date it matures: the continuous pass below.
                continuousFills.add(fill.seqNo());
                return;
            }
            accumulator.accumulateFill(fill);
            counted.add(fill.seqNo());
            metrics.incrementFillsAccumulated();
        } else if (event instanceof BustEvent bust) {
            applyDateBust(bust, businessDate);
        } else if (event instanceof CorrectionEvent correction) {
            applyDateCorrection(correction, businessDate);
        }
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
        long position = 0L;
        for (final Map.Entry<LocalDate, Long> entry : source.dayEnds.firstDates().entrySet()) {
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
        final TradeDates tradeDates = TradeDates.of(source.dayEnds.firstDates(), businessDate);
        // T-0599: the trading day before; every trading date from the first settled date is settled in turn.
        final LocalDate previous = new DayEndIndex(calendar).previousBusinessDay(businessDate);
        // T-0271: from what is still needed, not from the start of the venue's run.
        eventSource.seekTo(source.released);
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

    /// T-0307: one source of the settlement events, with its own day-end records and release.
    private static final class Source {
        private final EodEventSource events;
        private final DayEnds dayEnds;
        private @Nullable LongConsumer release;
        /// T-0271: no event at or before this position is read again.
        private long released;

        Source(final EodEventSource eventsArg, final DayEnds dayEndsArg) {
            this.events = eventsArg;
            this.dayEnds = dayEndsArg;
        }
    }

    /// T-0599 (review of the branch): for the reset between system tests, with the sources' records: nothing is
    /// released any more, so a date settled before the reset is no longer taken for settled after it.
    public synchronized void startAfresh() {
        for (final Source source : sources) {
            source.released = 0L;
        }
        lastSettledDate = null;
    }

    /// T-0599: where a source's dates end.
    ///
    /// @param source the source's index
    /// @return its day ends
    public DayEnds dayEnds(final int source) {
        return sources.get(source).dayEnds;
    }

    /// T-0599 (ADR 062, section 2): waits until every source has a record that ends `businessDate`.
    ///
    /// @param businessDate the date
    /// @param timeout how long to wait in all
    /// @return the index of a source that has none, or -1 if every one has
    public int awaitEnds(final LocalDate businessDate, final java.time.Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        for (int i = 0; i < sources.size(); i++) {
            long left = Math.max(0L, deadline - System.nanoTime());
            if (sources.get(i).dayEnds.awaitEnd(businessDate, java.time.Duration.ofNanos(left)) < 0L) {
                return i;
            }
        }
        return -1;
    }

    /// T-0599: the longest settlement lag of the `CONTINUOUS` instruments, in business days.
    ///
    /// @return the lag, 0 without one
    public int maxContinuousLagDays() {
        return hasContinuousInstruments ? maxContinuousLagDays : 0;
    }

    /// T-0523 (ADR 061, section 3): whether a business date is settled: its settlement file is in the output
    /// directory, or (T-0599, ADR 062 section 1) a source has let go of a record the date's file needs (past the
    /// start of its lookback), so it cannot be written again whole. The files are settlement's record of what is
    /// settled: a file moved out has its date settled again, where every record it needs is still held.
    ///
    /// @param businessDate the date
    /// @param firstSettled the first date settlement settles
    /// @return `true` if it is settled
    public boolean isSettled(final LocalDate businessDate, final LocalDate firstSettled) {
        if (hasFile(businessDate)) {
            return true;
        }
        LocalDate lookback = lookback(businessDate);
        for (final Source source : sources) {
            // T-0599 (review of the branch): what the source let go of itself counts too (a shard's, as it reads)
            long released = Math.max(source.released, source.dayEnds.heldFrom());
            if (released > 0L && source.dayEnds.end(businessDate) >= 0L
                    && released > neededFrom(source.dayEnds, businessDate, lookback, firstSettled)) {
                return true;
            }
        }
        return false;
    }

    /// T-0599 (ADR 062, section 1): the latest date before `date` whose settlement file is in the output directory.
    ///
    /// @param date the date
    /// @return that date, or `null` if there is none
    public @Nullable LocalDate latestFileBefore(final LocalDate date) {
        if (!Files.isDirectory(outputDir)) {
            return null;
        }
        String prefix = "settlement_";
        String suffix = "_" + shardId + "." + format.fileExtension();
        LocalDate latest = null;
        try (java.util.stream.Stream<Path> files = Files.list(outputDir)) {
            for (final Path file : (Iterable<Path>) files::iterator) {
                String name = file.getFileName().toString();
                if (!name.startsWith(prefix) || !name.endsWith(suffix)) {
                    continue;
                }
                try {
                    LocalDate filed = LocalDate.parse(name.substring(prefix.length(), name.length() - suffix.length()));
                    if (filed.isBefore(date) && (latest == null || filed.isAfter(latest))) {
                        latest = filed;
                    }
                } catch (final java.time.format.DateTimeParseException e) {
                    LOG.debug("Not a settlement file: {}", file);
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to list the settlement files in " + outputDir, e);
        }
        return latest;
    }

    /// T-0599: whether a business date's settlement file is in the output directory.
    ///
    /// @param businessDate the date
    /// @return `true` if it is
    public boolean hasFile(final LocalDate businessDate) {
        return Files.exists(settlementFilePath(businessDate));
    }

    /// T-0599 (ADR 062, section 2): a source's records before this position can be let go of: the end of the
    /// latest date before `firstDate` that is settled, and whose `CONTINUOUS` fills (the longest lag after it)
    /// are all in settled files.
    ///
    /// @param source the source's index
    /// @param firstDate the first date of a day-end record just read
    /// @param firstSettled the first date settlement settles
    /// @return the position, or 0 for none
    public long letGoBefore(final int source, final LocalDate firstDate, final LocalDate firstSettled) {
        DayEnds dayEnds = sources.get(source).dayEnds;
        NavigableMap<LocalDate, Long> firsts = dayEnds.firstDates();
        for (final LocalDate date : firsts.headMap(firstDate, false).descendingKeySet()) {
            LocalDate matured = hasContinuousInstruments ? calendar.settlementDate(date, maxContinuousLagDays) : date;
            if (date.isBefore(firstSettled)) {
                return 0L;
            }
            if (hasFile(date) && (matured.equals(date) || hasFile(matured))) {
                return Math.max(0L, dayEnds.end(date));
            }
        }
        return 0L;
    }

    private Path settlementFilePath(final LocalDate businessDate) {
        return outputDir.resolve(settlementFileName(businessDate) + "." + format.fileExtension());
    }

    private String settlementFileName(final LocalDate businessDate) {
        return "settlement_" + businessDate + "_" + shardId;
    }
}
