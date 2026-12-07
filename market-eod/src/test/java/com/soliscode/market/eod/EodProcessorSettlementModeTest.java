/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

/// T-0253 (Rules EOD-5, EOD-12, EOD-13) — an `EOD_BATCH` instrument's fills are in the file of
/// the date they traded, a `CONTINUOUS` instrument's in the file of the date they mature, and no
/// fill is in two files or in none.
///
/// January 2025, Monday to Friday: Monday the 20th to Thursday the 23rd. AAPL is `EOD_BATCH`
/// with a lag of 2; MSFT is `CONTINUOUS` with a lag of 1.
@Tag("unit")
class EodProcessorSettlementModeTest {

    private static final LocalDate MONDAY = LocalDate.of(2025, 1, 20);
    private static final LocalDate TUESDAY = LocalDate.of(2025, 1, 21);
    private static final LocalDate WEDNESDAY = LocalDate.of(2025, 1, 22);
    private static final LocalDate THURSDAY = LocalDate.of(2025, 1, 23);
    private static final int AAPL = 1;
    private static final int MSFT = 2;
    /// The first settled date: before every date here.
    private static final LocalDate FIRST = LocalDate.of(2025, 1, 1);

    private Path dir;
    private PositionedEventSource source;
    private EodProcessor processor;

    @BeforeEach
    void setUp(final @TempDir Path tempDir) {
        dir = tempDir;
        source = new PositionedEventSource();
        TradingCalendar weekdays = date -> date.getDayOfWeek().getValue() <= 5;
        BusinessCalendar calendar = new BusinessCalendar(weekdays);
        processor = new EodProcessor(source, new ListDayEnds(source.events, 1, calendar),
                new SettlementPositionAccumulator(), new CsvSettlementFormat(), tempDir, new EodMetrics(), calendar,
                instrumentId -> instrumentId == MSFT ? 1 : 2,
                instrumentId -> Map.of(AAPL, "AAPL", MSFT, "MSFT").getOrDefault(instrumentId, ""), 0,
                Set.of(MSFT));
    }

    @Test
    @DisplayName("each fill is in the file of its instruments mode once")
    void eachFillIsInTheFileOfItsInstrumentsModeOnce() throws IOException {
        // Monday: one of each.
        source.add(fill(1, 7, AAPL, 100));
        source.add(fill(2, 7, MSFT, 10));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);
        // Tuesday: one of each again.
        source.add(fill(3, 7, AAPL, 200));
        source.add(fill(4, 7, MSFT, 20));
        source.add(ListDayEnds.cut(TUESDAY));
        processor.run(TUESDAY, FIRST);
        // Wednesday: nothing traded.
        source.add(ListDayEnds.cut(WEDNESDAY));
        processor.run(WEDNESDAY, FIRST);

        assertThat(rows(MONDAY)).as("Monday's AAPL; MSFT's Monday fill matures on Tuesday")
                .containsExactly("2025-01-20,7,1,AAPL,100,0,100,100,1,2025-01-22");
        assertThat(rows(TUESDAY)).as("Tuesday's AAPL, and MSFT's fill that matures today, dated today")
                .containsExactly(
                        "2025-01-21,7,1,AAPL,200,0,200,200,1,2025-01-23",
                        "2025-01-21,7,2,MSFT,10,0,10,10,1,2025-01-21");
        assertThat(rows(WEDNESDAY)).as("MSFT's Tuesday fill").containsExactly(
                "2025-01-22,7,2,MSFT,20,0,20,20,1,2025-01-22");
    }

    @Test
    @DisplayName("a continuous fill busted before it matures is not settled")
    void aContinuousFillBustedBeforeItMaturesIsNotSettled() throws IOException {
        source.add(fill(1, 7, MSFT, 10));
        source.add(fill(2, 7, MSFT, 5));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);
        source.add(new BustEvent(3, 1, 7, MSFT, 0, 10_000L, 10));
        source.add(ListDayEnds.cut(TUESDAY));
        processor.run(TUESDAY, FIRST);

        assertThat(rows(MONDAY)).isEmpty();
        assertThat(rows(TUESDAY)).containsExactly("2025-01-21,7,2,MSFT,5,0,5,5,1,2025-01-21");
    }

    @Test
    @DisplayName("a continuous fill corrected before it matures settles corrected; others' are not applied")
    void aContinuousFillCorrectedBeforeItMaturesSettlesCorrected() throws IOException {
        source.add(fill(1, 7, MSFT, 10));
        source.add(fill(2, 7, AAPL, 100));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);
        source.add(new CorrectionEvent(3, 1, 7, MSFT, 0, 10_000L, 10, 10_000L, 6));
        source.add(fill(4, 7, MSFT, 20));
        source.add(new CorrectionEvent(5, 4, 7, MSFT, 0, 10_000L, 20, 10_000L, 15));
        // A bust of Monday's AAPL fill, settled in Monday's file: not a fill of Tuesday, nor maturing.
        source.add(new BustEvent(6, 2, 7, AAPL, 0, 10_000L, 100));
        source.add(ListDayEnds.cut(TUESDAY));
        processor.run(TUESDAY, FIRST);
        source.add(ListDayEnds.cut(WEDNESDAY));
        processor.run(WEDNESDAY, FIRST);

        assertThat(rows(MONDAY)).containsExactly("2025-01-20,7,1,AAPL,100,0,100,100,1,2025-01-22");
        assertThat(rows(TUESDAY)).as("Monday's MSFT fill, corrected")
                .containsExactly("2025-01-21,7,2,MSFT,6,0,6,6,1,2025-01-21");
        assertThat(rows(WEDNESDAY)).as("Tuesday's MSFT fill, corrected, and no AAPL bust")
                .containsExactly("2025-01-22,7,2,MSFT,15,0,15,15,1,2025-01-22");
    }

    @Test
    @DisplayName("a continuous fill maturing on a date closed with the next one is in that date's file")
    void aContinuousFillMaturingOnADateClosedWithTheNextOneIsInThatDatesFile() throws IOException {
        source.add(fill(1, 7, MSFT, 10));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);
        // Tuesday, when it matures, and Wednesday end at one record (T-0599: a range of dates).
        source.add(fill(2, 7, AAPL, 50));
        source.add(ListDayEnds.cut(WEDNESDAY));
        processor.run(TUESDAY, FIRST);
        processor.run(WEDNESDAY, FIRST);
        source.add(ListDayEnds.cut(THURSDAY));
        processor.run(THURSDAY, FIRST);

        assertThat(rows(TUESDAY)).as("the range's first date: its trades, and the fill maturing on it")
                .containsExactly("2025-01-21,7,1,AAPL,50,0,50,50,1,2025-01-23",
                        "2025-01-21,7,2,MSFT,10,0,10,10,1,2025-01-21");
        assertThat(rows(WEDNESDAY)).isEmpty();
        assertThat(rows(THURSDAY)).as("not again").isEmpty();
    }

    /// T-0271: after each run the source is told what it can let go of: the cut of the latest
    /// date whose continuous fills have all matured (MSFT settles T+1). The files are unchanged.
    @Test
    @DisplayName("after each run the source is told what no run reads again")
    void afterEachRunTheSourceIsToldWhatNoRunReadsAgain() throws IOException {
        List<Long> released = new ArrayList<>();
        processor.onRelease(released::add, 1);
        source.add(fill(1, 7, AAPL, 100));
        source.add(fill(2, 7, MSFT, 10));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);
        assertThat(released).as("Monday's MSFT fill matures on Tuesday").isEmpty();
        source.add(fill(3, 7, AAPL, 200));
        source.add(fill(4, 7, MSFT, 20));
        source.add(ListDayEnds.cut(TUESDAY));
        processor.run(TUESDAY, FIRST);
        source.add(ListDayEnds.cut(WEDNESDAY));
        processor.run(WEDNESDAY, FIRST);

        assertThat(released).as("the ends of Monday and Tuesday").containsExactly(3L, 6L);
        assertThat(rows(TUESDAY)).containsExactly(
                "2025-01-21,7,1,AAPL,200,0,200,200,1,2025-01-23",
                "2025-01-21,7,2,MSFT,10,0,10,10,1,2025-01-21");
        assertThat(rows(WEDNESDAY)).containsExactly("2025-01-22,7,2,MSFT,20,0,20,20,1,2025-01-22");
    }

    /// T-0523 (ADR 061, section 3): a date whose records the source let go of counts as settled, so a file moved
    /// out is not written again empty; a date whose records are held is settled again.
    @Test
    @DisplayName("a date whose records were let go counts as settled when its file is moved out")
    void aDateWhoseRecordsWereLetGoCountsAsSettled() throws IOException {
        List<Long> released = new ArrayList<>();
        processor.onRelease(released::add, 1);
        source.add(fill(1, 7, AAPL, 100));
        source.add(ListDayEnds.cut(MONDAY));
        processor.run(MONDAY, FIRST);
        assertThat(processor.isSettled(MONDAY, FIRST)).isTrue();
        assertThat(processor.isSettled(TUESDAY, FIRST)).isFalse();
        source.add(ListDayEnds.cut(TUESDAY));
        processor.run(TUESDAY, FIRST);
        Path tuesday = dir.resolve("settlement_" + TUESDAY + "_0.csv");
        Files.delete(tuesday);
        assertThat(processor.isSettled(TUESDAY, FIRST))
                .as("Monday's fills, which mature in Tuesday's file, were let go: it cannot be written again whole")
                .isTrue();
        source.add(ListDayEnds.cut(WEDNESDAY));
        processor.run(WEDNESDAY, FIRST);
        Files.delete(dir.resolve("settlement_" + MONDAY + "_0.csv"));
        assertThat(released).as("Monday's records were let go").isNotEmpty();
        assertThat(processor.isSettled(MONDAY, FIRST)).as("not settled again from nothing").isTrue();
    }

    private static FillEvent fill(final long seq, final int account, final int instrument, final long quantity) {
        return new FillEvent(seq, 1000L + seq, account, instrument, 0, 10_000L, quantity, 0L);
    }

    private List<String> rows(final LocalDate date) throws IOException {
        List<String> lines = Files.readAllLines(dir.resolve("settlement_" + date + "_0.csv"));
        return lines.subList(1, lines.size() - 1);
    }

    /// A source whose event `n` (from 1) is at position `n`.
    private static final class PositionedEventSource implements EodEventSource {
        private final List<Object> events = new ArrayList<>();
        private int position;

        void add(final Object event) {
            events.add(event);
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
}
