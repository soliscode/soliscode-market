/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.TradingCalendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0246, T-0599 — which events are a business date's: those after the day-end record of the date before it,
/// up to its own, found from the records (ADR 062); a run that is interrupted writes nothing, and the run that
/// follows writes the file the first one would have.
@Tag("unit")
class EodProcessorCutTest {

    /// A Friday.
    private static final LocalDate FRIDAY = LocalDate.of(2025, 1, 17);
    private static final LocalDate MONDAY = LocalDate.of(2025, 1, 20);
    private static final int AAPL = 1;
    private static final int MSFT = 2;
    /// The first settled date: before every date here.
    private static final LocalDate FIRST = LocalDate.of(2025, 1, 1);

    private Path dir;
    private PositionedEventSource source;
    private BusinessCalendar calendar;
    private FailingFormat format;
    private EodProcessor processor;

    @BeforeEach
    void setUp(final @TempDir Path tempDir) {
        dir = tempDir;
        source = new PositionedEventSource();
        format = new FailingFormat();
        TradingCalendar trading = date -> date.getDayOfWeek().getValue() <= 5 && !date.equals(MONDAY.plusDays(1));
        calendar = new BusinessCalendar(trading);
        processor = new EodProcessor(source, source.dayEnds(calendar), new SettlementPositionAccumulator(), format,
                tempDir, new EodMetrics(), calendar,
                instrumentId -> instrumentId == MSFT ? 1 : 2,
                instrumentId -> Map.of(AAPL, "AAPL", MSFT, "MSFT").getOrDefault(instrumentId, ""));
    }

    @Test
    @DisplayName("a date holds the events after the cut of the date before it")
    void aDateHoldsTheEventsAfterTheCutOfTheDateBeforeIt() throws IOException {
        source.add(fill(1, 7, AAPL, 0, 100));
        source.add(ListDayEnds.cut(FRIDAY));
        processor.run(FRIDAY, FIRST);
        source.add(fill(2, 7, AAPL, 0, 30));
        source.add(fill(3, 8, AAPL, 1, 30));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);

        assertThat(rows(FRIDAY)).containsExactly("2025-01-17,7,1,AAPL,100,0,100,100,1,2025-01-22");
        assertThat(rows(MONDAY)).containsExactly(
                "2025-01-20,7,1,AAPL,30,0,30,30,1,2025-01-23",
                "2025-01-20,8,1,AAPL,0,30,-30,30,1,2025-01-23");
    }

    @Test
    @DisplayName("the settlement date is the instruments lag in business days past days that do not trade")
    void theSettlementDateIsTheInstrumentsLagInBusinessDaysPastDaysThatDoNotTrade() throws IOException {
        source.add(fill(1, 7, AAPL, 0, 10));
        source.add(fill(2, 7, MSFT, 0, 20));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);

        // Tuesday the 21st does not trade: one business day after Monday is Wednesday, two is Thursday.
        assertThat(rows(MONDAY)).containsExactly(
                "2025-01-20,7,1,AAPL,10,0,10,10,1,2025-01-23",
                "2025-01-20,7,2,MSFT,20,0,20,20,1,2025-01-22");
    }

    @Test
    @DisplayName("a run interrupted before its file writes the same file when it is started again")
    void aRunInterruptedBeforeItsFileWritesTheSameFileWhenItIsStartedAgain() throws IOException {
        source.add(fill(1, 7, AAPL, 0, 100));
        source.add(ListDayEnds.cut(FRIDAY));
        format.failNext = true;

        assertThatThrownBy(() -> processor.run(FRIDAY, FIRST)).isInstanceOf(UncheckedIOException.class);

        assertThat(dir.resolve("settlement_" + FRIDAY + "_0.csv")).doesNotExist();
        assertThat(dir.toFile().list()).as("nothing is saved but the files")
                .noneMatch(name -> name.startsWith("watermark_") || name.startsWith("floor_"));

        // Trading goes on before the run is started again; a restart is a new processor.
        source.add(fill(2, 7, AAPL, 0, 999));
        EodProcessor restarted = new EodProcessor(source, source.dayEnds(new BusinessCalendar()),
                new SettlementPositionAccumulator(), new CsvSettlementFormat(), dir, new EodMetrics());
        restarted.run(FRIDAY, FIRST);

        assertThat(rows(FRIDAY)).containsExactly("2025-01-17,7,1,,100,0,100,100,1,2025-01-21");

        source.add(ListDayEnds.cut(MONDAY));
        restarted.run(MONDAY, FIRST);
        assertThat(rows(MONDAY)).as("what traded after the cut is the next date's")
                .containsExactly("2025-01-20,7,1,,999,0,999,999,1,2025-01-22");
    }

    @Test
    @DisplayName("a run for a date already settled leaves its file alone")
    void aRunForADateAlreadySettledLeavesItsFileAlone() throws IOException {
        source.add(fill(1, 7, AAPL, 0, 100));
        source.add(ListDayEnds.cut(FRIDAY));
        processor.run(FRIDAY, FIRST);
        source.add(fill(2, 7, AAPL, 0, 5));

        processor.run(FRIDAY, FIRST);

        assertThat(rows(FRIDAY)).containsExactly("2025-01-17,7,1,AAPL,100,0,100,100,1,2025-01-22");
    }

    @Test
    @DisplayName("a bust or correction of a fill settled on an earlier date is not taken out of this date")
    void aBustOrCorrectionOfAFillSettledOnAnEarlierDateIsNotTakenOutOfThisDate() throws IOException {
        source.add(fill(1, 7, AAPL, 0, 100));
        source.add(ListDayEnds.cut(FRIDAY));
        processor.run(FRIDAY, FIRST);
        source.add(fill(2, 7, AAPL, 0, 40));
        source.add(new BustEvent(0L, 1L, 7, AAPL, 0, 10_000L, 100L));
        source.add(new CorrectionEvent(0L, 1L, 7, AAPL, 0, 10_000L, 100L, 10_000L, 60L));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);

        assertThat(rows(MONDAY)).containsExactly("2025-01-20,7,1,AAPL,40,0,40,40,1,2025-01-23");
    }

    @Test
    @DisplayName("a bust and a correction of fills of the date are applied")
    void aBustAndACorrectionOfFillsOfTheDateAreApplied() throws IOException {
        source.add(fill(1, 7, AAPL, 0, 100));
        source.add(fill(2, 7, AAPL, 0, 40));
        source.add(fill(3, 8, AAPL, 1, 50));
        source.add(new BustEvent(0L, 1L, 7, AAPL, 0, 10_000L, 100L));
        source.add(new CorrectionEvent(0L, 3L, 8, AAPL, 1, 10_000L, 50L, 10_000L, 45L));
        source.add(ListDayEnds.cut(FRIDAY));
        processor.run(FRIDAY, FIRST);

        assertThat(rows(FRIDAY)).containsExactly(
                "2025-01-17,7,1,AAPL,40,0,40,40,1,2025-01-22",
                "2025-01-17,8,1,AAPL,0,45,-45,45,1,2025-01-22");
    }

    /// T-0252: only `settlement_{date}_{shard}.csv` marks a date as settled. A file under the name
    /// used before is left as it is and not looked for.
    @Test
    @DisplayName("a file under the name used before T0252 is ignored")
    void aFileUnderTheNameUsedBeforeT0252IsIgnored() throws IOException {
        Path oldName = Files.writeString(dir.resolve("settlement-" + FRIDAY + ".csv"), "written before the upgrade");
        source.add(fill(1, 7, AAPL, 0, 100));
        source.add(ListDayEnds.cut(FRIDAY));

        processor.run(FRIDAY, FIRST);

        assertThat(rows(FRIDAY)).containsExactly("2025-01-17,7,1,AAPL,100,0,100,100,1,2025-01-22");
        assertThat(oldName).hasContent("written before the upgrade");
    }

    @Test
    @DisplayName("a date with no events has an empty file")
    void aDateWithNoEventsHasAnEmptyFile() throws IOException {
        source.add(fill(1, 7, AAPL, 0, 100));
        source.add(ListDayEnds.cut(FRIDAY));
        processor.run(FRIDAY, FIRST);
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);

        assertThat(rows(MONDAY)).isEmpty();
    }

    @Test
    @DisplayName("a date with no day-end record yet is not settled")
    void aDateWithNoDayEndRecordYetIsNotSettled() {
        source.add(fill(1, 7, AAPL, 0, 100));

        assertThatThrownBy(() -> processor.run(FRIDAY, FIRST)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no day-end record");
        assertThat(dir.resolve("settlement_" + FRIDAY + "_0.csv")).doesNotExist();
    }

    private static FillEvent fill(final long fillId, final int account, final int instrument, final int side,
            final long quantity) {
        return new FillEvent(fillId, 1000L + fillId, account, instrument, side, 10_000L, quantity, 0L);
    }

    private List<String> rows(final LocalDate date) throws IOException {
        List<String> lines = Files.readAllLines(dir.resolve("settlement_" + date + "_0.csv"));
        assertThat(lines.get(lines.size() - 1)).as("the trailer counts the rows")
                .startsWith("TRAILER,RecordCount=" + (lines.size() - 2) + ",ControlSum=");
        return lines.subList(1, lines.size() - 1);
    }

    /// A source whose event `n` (from 1) is at position `n`, with the positions of the interface.
    private static final class PositionedEventSource implements EodEventSource {
        private final List<Object> events = new ArrayList<>();
        private int position;

        void add(final Object event) {
            events.add(event);
        }

        /// Event `n` is at position `n`.
        DayEnds dayEnds(final BusinessCalendar calendar) {
            return new ListDayEnds(events, 1, calendar);
        }

        @Override
        public void seekTo(final long positionArg) {
            position = (int) positionArg;
        }

        @Override
        public boolean hasNext(final long maxSeqNo) {
            return position < events.size() && position + 1 <= maxSeqNo;
        }

        @Override
        public Object next() {
            return events.get(position++);
        }

        @Override
        public long currentPosition() {
            return position;
        }

        @Override
        public void close() {
        }
    }

    /// The CSV format, which can be made to fail once.
    private static final class FailingFormat extends CsvSettlementFormat {
        private boolean failNext;

        @Override
        public void write(final List<SettlementRecord> records, final OutputStream out) throws IOException {
            if (failNext) {
                failNext = false;
                throw new IOException("disk full");
            }
            super.write(records, out);
        }
    }
}
