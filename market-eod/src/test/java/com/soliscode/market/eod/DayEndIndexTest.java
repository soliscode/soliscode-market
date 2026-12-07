/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0599 (ADR 062, section 1) — where a date's records start and end, from the day-end records alone.
///
/// January 2025, Monday to Friday: Friday the 17th, Monday the 20th to Thursday the 23rd.
@Tag("unit")
class DayEndIndexTest {

    private static final LocalDate THU16 = LocalDate.of(2025, 1, 16);
    private static final LocalDate FRI = LocalDate.of(2025, 1, 17);
    private static final LocalDate MON = LocalDate.of(2025, 1, 20);
    private static final LocalDate TUE = LocalDate.of(2025, 1, 21);
    private static final LocalDate WED = LocalDate.of(2025, 1, 22);
    private static final LocalDate THU = LocalDate.of(2025, 1, 23);
    private static final LocalDate FIRST = LocalDate.of(2025, 1, 1);

    private final DayEndIndex index = new DayEndIndex(new BusinessCalendar());

    @Test
    @DisplayName("a shard's first close ends its own date with every record before it")
    void aShardsFirstCloseEndsItsOwnDateWithEveryRecordBeforeIt() {
        index.addClose(10L, 0L, n(FRI));

        assertThat(index.end(FRI)).isEqualTo(10L);
        assertThat(index.end(THU16)).as("not a date of the first close's").isEqualTo(-1L);
        assertThat(index.start(FRI, FIRST, null)).isZero();
    }

    @Test
    @DisplayName("a close of several dates gives the first its records and the others none")
    void aCloseOfSeveralDatesGivesTheFirstItsRecordsAndTheOthersNone() {
        index.addClose(10L, 0L, n(FRI));
        index.addClose(30L, n(FRI), n(WED)); // Monday to Wednesday in one record

        assertThat(index.start(MON, FIRST, null)).isEqualTo(10L);
        assertThat(index.end(MON)).isEqualTo(30L);
        assertThat(index.start(TUE, FIRST, null)).as("empty").isEqualTo(30L);
        assertThat(index.end(TUE)).isEqualTo(30L);
        assertThat(index.start(WED, FIRST, null)).isEqualTo(30L);
        assertThat(index.end(THU)).isEqualTo(-1L);
        assertThat(index.firstDates()).containsEntry(FRI, 10L).containsEntry(MON, 30L).hasSize(2);
    }

    @Test
    @DisplayName("a close read twice is kept once")
    void aCloseReadTwiceIsKeptOnce() {
        assertThat(index.addClose(10L, 0L, n(FRI))).isTrue();
        assertThat(index.addClose(10L, 0L, n(FRI))).as("read again").isFalse();
        assertThat(index.addClose(5L, n(THU16), n(MON))).isFalse();
        assertThat(index.addClose(11L, n(MON), n(FRI))).as("not a range").isFalse();

        assertThat(index.firstDates()).hasSize(1);
        assertThat(index.end(MON)).isEqualTo(-1L);
    }

    @Test
    @DisplayName("a refused RFQ cut sent with the next date's gives its date both days' trades")
    void aRefusedRfqCutSentWithTheNextDatesGivesItsDateBothDaysTrades() {
        // Monday's cut refused; Tuesday's run sends Monday's, then Tuesday's, after both days' trades.
        index.addMarker(40L, n(MON));
        index.addMarker(41L, n(TUE));

        assertThat(index.start(MON, FIRST, null)).isZero();
        assertThat(index.end(MON)).isEqualTo(40L);
        assertThat(index.start(TUE, FIRST, null)).isEqualTo(40L);
        assertThat(index.end(TUE)).as("none of the trades: they are Monday's").isEqualTo(41L);
    }

    @Test
    @DisplayName("an RFQ marker of an earlier date sent again ends nothing")
    void anRfqMarkerOfAnEarlierDateSentAgainEndsNothing() {
        index.addMarker(10L, n(FRI));
        index.addMarker(20L, n(MON));
        index.addMarker(25L, n(FRI)); // a re-run's
        index.addMarker(30L, n(WED)); // after a gap: Tuesday and Wednesday

        assertThat(index.end(MON)).isEqualTo(20L);
        assertThat(index.end(TUE)).isEqualTo(30L);
        assertThat(index.start(TUE, FIRST, null)).isEqualTo(20L);
        assertThat(index.start(WED, FIRST, null)).as("the range's second date is empty").isEqualTo(30L);
    }

    @Test
    @DisplayName("a day before the first settled date bounds nothing but the latest settled date does")
    void aDayBeforeTheFirstSettledDateBoundsNothingButTheLatestSettledDateDoes() {
        index.addMarker(10L, n(THU16)); // settled by an earlier log
        index.addMarker(20L, n(FRI)); // a starting point's marker: Friday is never settled
        index.addMarker(30L, n(MON));

        assertThat(index.start(MON, MON, null)).as("a fresh venue: every record before").isZero();
        assertThat(index.start(MON, MON, THU16)).as("after the latest date with a file").isEqualTo(10L);
        assertThat(index.start(TUE, MON, THU16)).as("Monday is settled: it bounds Tuesday").isEqualTo(30L);
    }

    @Test
    @DisplayName("the test reset forgets every record")
    void theTestResetForgetsEveryRecord() {
        index.addClose(10L, 0L, n(FRI));
        index.reset();
        index.addClose(3L, 0L, n(MON));

        assertThat(index.end(FRI)).isEqualTo(-1L);
        assertThat(index.end(MON)).isEqualTo(3L);
        assertThat(index.lastPosition()).isEqualTo(3L);
    }

    @Test
    @DisplayName("a range over days that do not trade has its first trading day as its first date")
    void aRangeOverDaysThatDoNotTradeHasItsFirstTradingDayAsItsFirstDate() {
        index.addClose(10L, 0L, n(FRI));
        index.addClose(20L, n(FRI), n(MON));

        assertThat(index.firstDates()).containsEntry(MON, 20L);
        assertThat(index.previousBusinessDay(MON)).isEqualTo(FRI);
        assertThat(DayEndIndex.covers(0L, n(FRI), n(FRI))).isTrue();
        assertThat(DayEndIndex.covers(n(FRI), n(MON), n(FRI))).isFalse();
    }

    private static long n(final LocalDate date) {
        return DayEndIndex.toNumber(date);
    }
}
