/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.FillEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0599 (ADR 062) — what the processor works out from a source's day ends: what a shard's source may let go of as
/// it reads, the latest date with a file, the records a date's file needs, and a recording that starts after them.
///
/// January 2025, Monday to Friday: Monday the 20th to Friday the 24th. Instrument 2 is `CONTINUOUS` with a lag of 1.
@Tag("unit")
class EodProcessorDayEndsTest {

    private static final LocalDate MON = LocalDate.of(2025, 1, 20);
    private static final LocalDate TUE = LocalDate.of(2025, 1, 21);
    private static final LocalDate WED = LocalDate.of(2025, 1, 22);
    private static final LocalDate THU = LocalDate.of(2025, 1, 23);
    private static final LocalDate FIRST = LocalDate.of(2025, 1, 1);
    private static final int BATCH = 1;
    private static final int CONTINUOUS = 2;

    @Test
    @DisplayName("a shard's source lets go of the records before the latest settled date whose fills have all matured")
    void aShardsSourceLetsGoBeforeTheLatestSettledDateWhoseFillsHaveAllMatured(@TempDir final Path dir)
            throws IOException {
        DayEndIndex days = days(10L, MON, 20L, TUE, 30L, WED);
        EodProcessor batch = processor(days, dir, Set.of());
        assertThat(batch.letGoBefore(0, WED, FIRST)).as("no date settled").isZero();
        file(dir, MON);
        assertThat(batch.letGoBefore(0, WED, FIRST)).as("Monday settled").isEqualTo(10L);
        file(dir, TUE);
        assertThat(batch.letGoBefore(0, WED, FIRST)).as("the latest settled before Wednesday").isEqualTo(20L);
        assertThat(batch.letGoBefore(0, WED, WED)).as("a date before the first settled date bounds nothing")
                .isZero();

        EodProcessor continuous = processor(days, dir, Set.of(CONTINUOUS));
        continuous.onRelease(position -> { }, 1);
        assertThat(continuous.letGoBefore(0, WED, FIRST))
                .as("Tuesday's fills mature on Wednesday, which has no file: only Monday's go").isEqualTo(10L);
        assertThat(continuous.maxContinuousLagDays()).isEqualTo(1);
        assertThat(batch.maxContinuousLagDays()).isZero();
    }

    @Test
    @DisplayName("the latest date with a file is found among the settlement files only")
    void theLatestDateWithAFileIsFoundAmongTheSettlementFilesOnly(@TempDir final Path dir) throws IOException {
        EodProcessor processor = processor(days(10L, MON), dir.resolve("absent"), Set.of());
        assertThat(processor.latestFileBefore(WED)).as("no directory").isNull();

        processor = processor(days(10L, MON), dir, Set.of());
        file(dir, MON);
        file(dir, WED);
        Files.writeString(dir.resolve("settlement_not-a-date_0.csv"), "");
        Files.writeString(dir.resolve("settlement_" + TUE + "_1.csv"), ""); // another shard id's
        Files.writeString(dir.resolve("watermark_" + TUE + "_0.txt"), "5"); // an earlier release's

        assertThat(processor.latestFileBefore(WED)).isEqualTo(MON);
        assertThat(processor.latestFileBefore(THU)).isEqualTo(WED);
        assertThat(processor.latestFileBefore(MON)).isNull();
        assertThat(processor.hasFile(MON)).isTrue();
        assertThat(processor.hasFile(TUE)).isFalse();
    }

    @Test
    @DisplayName("a recording that starts after the records a date's file needs fails that date and writes nothing")
    void aRecordingThatStartsAfterTheRecordsADatesFileNeedsFailsThatDate(@TempDir final Path dir) {
        LateDayEnds late = new LateDayEnds(days(10L, MON, 20L, TUE), 15L);
        EodProcessor processor = processor(late, dir, Set.of());

        assertThatThrownBy(() -> processor.run(MON, FIRST)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("holds no record before position 15");
        assertThatThrownBy(() -> processor.run(TUE, FIRST)).as("starts after Monday's record, at 10: before 15")
                .isInstanceOf(IllegalStateException.class);
        assertThat(dir.resolve("settlement_" + MON + "_0.csv")).doesNotExist();
        assertThat(dir.resolve("settlement_" + TUE + "_0.csv")).doesNotExist();
    }

    @Test
    @DisplayName("a recording that starts after Monday's close settles Tuesday, but not Wednesday's maturing fills")
    void aLateRecordingSettlesWhatItHoldsButNotOlderMaturingFills(@TempDir final Path dir) throws IOException {
        LateDayEnds late = new LateDayEnds(days(10L, MON, 20L, TUE, 30L, WED), 10L);
        EodProcessor batch = processor(late, dir, Set.of());
        batch.run(TUE, FIRST);
        assertThat(dir.resolve("settlement_" + TUE + "_0.csv")).exists();

        EodProcessor continuous = processor(new LateDayEnds(days(10L, MON, 20L, TUE, 30L, WED), 15L),
                dir.resolve("continuous"), Set.of(CONTINUOUS));
        continuous.onRelease(position -> { }, 1);
        assertThatThrownBy(() -> continuous.run(WED, FIRST)).as("Tuesday's maturing fills start before 15")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a date whose needed records were let go of counts as settled; one whose records are held does not")
    void aDateWhoseNeededRecordsWereLetGoOfCountsAsSettled(@TempDir final Path dir) {
        List<Long> released = new ArrayList<>();
        EodProcessor processor = processor(days(10L, MON, 20L, TUE, 30L, WED), dir, Set.of());
        processor.onRelease(released::add, 0);
        assertThat(processor.isSettled(TUE, FIRST)).isFalse();
        processor.run(MON, FIRST);
        processor.run(TUE, FIRST);
        assertThat(released).containsExactly(10L, 20L);

        assertThat(processor.isSettled(TUE, FIRST)).as("its file").isTrue();
        assertThat(processor.isSettled(WED, FIRST)).as("released up to Tuesday's end: Wednesday's records are held")
                .isFalse();
        assertThat(processor.isSettled(THU, FIRST)).as("no record ends Thursday").isFalse();
        assertThat(processor.dayEnds(0).end(WED)).isEqualTo(30L);
        assertThat(processor.awaitEnds(THU, Duration.ZERO)).isZero();
        assertThat(processor.awaitEnds(WED, Duration.ZERO)).isEqualTo(-1);
    }

    /// Review of T-0599: after the test reset (records from 1 again, day ends forgotten) a date is settled again.
    @Test
    @DisplayName("after the test reset nothing counts as released and a date is settled again")
    void afterTheTestResetNothingCountsAsReleased(@TempDir final Path dir) throws IOException {
        DayEndIndex days = days(10L, MON, 20L, TUE);
        EodProcessor processor = processor(days, dir, Set.of());
        processor.onRelease(position -> { }, 0);
        processor.run(MON, FIRST);
        processor.run(TUE, FIRST);
        Files.delete(dir.resolve("settlement_" + MON + "_0.csv"));
        Files.delete(dir.resolve("settlement_" + TUE + "_0.csv"));
        days.reset();
        days.addMarker(3L, DayEndIndex.toNumber(MON));
        assertThat(processor.isSettled(MON, FIRST)).as("released up to 20 before the reset").isTrue();

        processor.startAfresh();

        assertThat(processor.isSettled(MON, FIRST)).isFalse();
        assertThat(processor.lastSettledDate()).isNull();
        processor.run(MON, FIRST);
        assertThat(dir.resolve("settlement_" + MON + "_0.csv")).exists();
    }

    /// Review of T-0599: what a source let go of on its own (a shard's, as it reads) counts: a date whose records
    /// are gone counts as settled and is not written again from nothing.
    @Test
    @DisplayName("a date whose records the source let go of on its own counts as settled and is not written again")
    void aDateWhoseRecordsTheSourceLetGoOfOnItsOwnCountsAsSettled(@TempDir final Path dir) {
        LateDayEnds letGo = new LateDayEnds(days(10L, MON, 20L, TUE, 30L, WED), 0L, 20L);
        EodProcessor processor = processor(letGo, dir, Set.of());

        assertThat(processor.isSettled(TUE, FIRST)).as("Tuesday's records, after 10, were let go of").isTrue();
        assertThat(processor.isSettled(WED, FIRST)).as("Wednesday's, after 20, are held").isFalse();
        assertThatThrownBy(() -> processor.run(TUE, FIRST)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("let go of");
        assertThat(dir.resolve("settlement_" + TUE + "_0.csv")).doesNotExist();
        processor.run(WED, FIRST);
        assertThat(new LateDayEnds(days(10L, MON), 0L, 0L).heldFrom()).isZero();
    }

    /// Codex's branch review: a source that lets go of records a date needs while the date is being read (a shard's
    /// source reading its history at a start) writes no file with part of the day.
    @Test
    @DisplayName("records let go of while the date is read leave no file")
    void recordsLetGoOfWhileTheDateIsReadLeaveNoFile(@TempDir final Path dir) {
        long[] letGo = {0L};
        DayEndIndex index = days(10L, MON, 20L, TUE);
        DayEnds moving = new DayEnds() {
            @Override
            public long end(final LocalDate date) {
                return index.end(date);
            }

            @Override
            public long start(final LocalDate date, final LocalDate firstSettled,
                    final @Nullable LocalDate latestFiled) {
                return index.start(date, firstSettled, latestFiled);
            }

            @Override
            public long awaitEnd(final LocalDate date, final Duration timeout) {
                return end(date);
            }

            @Override
            public NavigableMap<LocalDate, Long> firstDates() {
                return index.firstDates();
            }

            @Override
            public long heldFrom() {
                return letGo[0];
            }
        };
        Positions source = new Positions() {
            @Override
            public Object next() {
                Object event = super.next();
                if (currentPosition() == 5L) {
                    letGo[0] = 20L; // the follower reached a later close and let go of Monday's records
                }
                return event;
            }
        };
        EodProcessor processor = new EodProcessor(source, moving, new SettlementPositionAccumulator(),
                new CsvSettlementFormat(), dir, new EodMetrics());

        assertThatThrownBy(() -> processor.run(MON, FIRST)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("let go of");
        assertThat(dir.resolve("settlement_" + MON + "_0.csv")).doesNotExist();
        assertThat(processor.isSettled(MON, FIRST)).as("its records are gone: it counts as settled").isTrue();
    }

    private static DayEndIndex days(final Object... positionsAndDates) {
        DayEndIndex index = new DayEndIndex(new BusinessCalendar());
        for (int i = 0; i < positionsAndDates.length; i += 2) {
            index.addMarker((Long) positionsAndDates[i], DayEndIndex.toNumber((LocalDate) positionsAndDates[i + 1]));
        }
        return index;
    }

    private static EodProcessor processor(final DayEnds days, final Path dir, final Set<Integer> continuous) {
        return new EodProcessor(new Positions(), days, new SettlementPositionAccumulator(), new CsvSettlementFormat(),
                dir, new EodMetrics(), new BusinessCalendar(), instrument -> instrument == CONTINUOUS ? 1 : 2,
                instrument -> "", 0, continuous);
    }

    private static void file(final Path dir, final LocalDate date) throws IOException {
        Files.writeString(dir.resolve("settlement_" + date + "_0.csv"), "");
    }

    /// A source with one fill at each position from 1 to 40, of instrument 1 below 25 and 2 from 25.
    private static class Positions implements com.soliscode.market.api.EodEventSource {
        private long position;

        @Override
        public void seekTo(final long positionArg) {
            position = positionArg;
        }

        @Override
        public boolean hasNext(final long maxSeqNo) {
            return position < 40L && position + 1 <= maxSeqNo;
        }

        @Override
        public Object next() {
            position++;
            int instrument = position < 25L ? BATCH : CONTINUOUS;
            return new FillEvent(position, position, 7, instrument, 0, 10_000L, 1L, 0L);
        }

        @Override
        public long currentPosition() {
            return position;
        }

        @Override
        public void close() {
        }
    }

    /// Day ends of a recording that starts on a later record.
    private record LateDayEnds(DayEndIndex index, long first, long letGo) implements DayEnds {

        LateDayEnds(final DayEndIndex indexArg, final long firstArg) {
            this(indexArg, firstArg, 0L);
        }

        @Override
        public long heldFrom() {
            return letGo;
        }

        @Override
        public long end(final LocalDate date) {
            return index.end(date);
        }

        @Override
        public long start(final LocalDate date, final LocalDate firstSettled, final @Nullable LocalDate latestFiled) {
            return index.start(date, firstSettled, latestFiled);
        }

        @Override
        public long awaitEnd(final LocalDate date, final Duration timeout) {
            return end(date);
        }

        @Override
        public NavigableMap<LocalDate, Long> firstDates() {
            return index.firstDates();
        }

        @Override
        public long firstPosition() {
            return first;
        }
    }
}
