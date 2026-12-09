/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.eod.BusinessCalendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0617 (ADR 067, section 5): RFQ's settlement records from RFQ's output: the trade legs are fills and the
/// `EOD_CUT` markers are day ends, by record number; a leg of an old schema version is left out; records are let
/// go of; the latest marker date answers only once caught up; the test reset keeps the source caught up.
@Tag("unit")
class RfqSettlementRecordsTest {

    private static final long LOG = 0x51L;

    /// What a record says, for comparing.
    private record Seen(long position, int kind, long orderId, long fillId, int accountId, int instrumentId, int side,
                        long price, long quantity) {
    }

    /// The reader as a test drives it.
    private static final class FakeReading implements RfqSettlementRecords.Reading {
        RfqOutput.@Nullable Handler handler;
        volatile boolean caughtUp;
        volatile @Nullable String failure;
        boolean started;
        boolean closed;

        void give(final long record, final RfqEvent event) {
            RfqOutput.Handler h = handler;
            if (h != null) {
                h.onEvent(new Place(LOG, LOG, RfqProtocol.SHARD, record, 1, record, record * 64L), event);
            }
        }

        @Override
        public void start() {
            started = true;
        }

        @Override
        public boolean caughtUp() {
            return caughtUp;
        }

        @Override
        public @Nullable String failure() {
            return failure;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private final FakeReading reading = new FakeReading();
    private final RfqSettlementRecords records = new RfqSettlementRecords(handler -> {
        reading.handler = handler;
        return reading;
    }, new BusinessCalendar(TradingCalendar.WEEKDAYS));

    private List<Seen> read(final long after) {
        List<Seen> seen = new ArrayList<>();
        try (SettlementRecordReader reader = records.openAfter(after)) {
            while (reader.next()) {
                seen.add(new Seen(reader.position(), reader.kind(), reader.orderId(), reader.fillId(),
                        reader.accountId(), reader.instrumentId(), reader.side(), reader.price(), reader.quantity()));
            }
        }
        return seen;
    }

    @Test
    @DisplayName("the legs are fills and the markers day ends, by record number; old legs are left out")
    void legsAreFillsAndMarkersDayEnds() throws Exception {
        CountDownLatch caughtUp = new CountDownLatch(1);
        records.start(caughtUp::countDown);
        records.start(() -> { }); // once
        assertThat(reading.started).isTrue();
        assertThat(records.latestMarkerDate()).as("not caught up yet").isEqualTo(RfqSettlementRecords.NOT_CAUGHT_UP);

        reading.give(1, OutputRfqEvent.other(RfqEvent.REQUEST_ACCEPTED, 50L));
        reading.give(2, OutputRfqEvent.leg(50L, 77L, 9, 1, 25L));
        reading.give(3, OutputRfqEvent.oldLeg(49L, 76L));
        reading.give(4, OutputRfqEvent.cut(20260105L));
        reading.give(5, OutputRfqEvent.leg(51L, 78L, 4, 0, 5L));
        reading.caughtUp = true;
        assertThat(caughtUp.await(5, TimeUnit.SECONDS)).as("told once caught up").isTrue();

        assertThat(read(0L)).containsExactly(
                new Seen(2L, SettlementRecordReader.FILL, 50L, 77L, 9, 3, 1, 10_000L, 25L),
                new Seen(5L, SettlementRecordReader.FILL, 51L, 78L, 4, 3, 0, 10_000L, 5L));
        assertThat(read(2L)).extracting(Seen::position).containsExactly(5L);
        assertThat(records.dayEnds().end(LocalDate.of(2026, 1, 5))).as("the marker's record").isEqualTo(4L);
        assertThat(records.dayEnds().awaitEnd(LocalDate.of(2026, 1, 6), Duration.ofMillis(30))).isEqualTo(-1L);
        assertThat(records.latestMarkerDate()).isEqualTo(20260105L);
        assertThat(records.lastPosition()).isEqualTo(5L);
        assertThat(records.isDurable()).isFalse();

        records.release(2L);
        assertThat(records.held()).isOne();
        assertThat(records.dayEnds().heldFrom()).isEqualTo(2L);
        records.close();
        assertThat(reading.closed).isTrue();
    }

    @Test
    @DisplayName("at a marker the records of the settled dates before it are let go of")
    void atAMarkerSettledDatesAreLetGoOf() {
        List<LocalDate> asked = new ArrayList<>();
        records.letGoWith(first -> {
            asked.add(first);
            return first.equals(LocalDate.of(2026, 1, 6)) ? 3L : 0L;
        });
        records.start(() -> { });
        reading.give(1, OutputRfqEvent.leg(50L, 77L, 9, 1, 25L));
        reading.give(2, OutputRfqEvent.cut(20260105L));
        reading.give(3, OutputRfqEvent.leg(51L, 78L, 9, 1, 25L));
        reading.give(4, OutputRfqEvent.cut(20260106L));
        reading.give(5, OutputRfqEvent.leg(52L, 79L, 9, 1, 25L));

        assertThat(asked).containsExactly(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 6));
        assertThat(read(0L)).extracting(Seen::position).containsExactly(5L);
    }

    @Test
    @DisplayName("the test reset leaves out the records held and keeps the source caught up")
    void theResetKeepsTheSourceCaughtUp() {
        records.start(() -> { });
        reading.give(1, OutputRfqEvent.leg(50L, 77L, 9, 1, 25L));
        reading.give(2, OutputRfqEvent.cut(20260105L));
        reading.caughtUp = true;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!records.caughtUp()) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.onSpinWait();
        }

        records.reset();

        assertThat(records.caughtUp()).as("still caught up").isTrue();
        assertThat(records.latestMarkerDate()).as("the markers before the reset are left out").isZero();
        assertThat(read(0L)).isEmpty();
        assertThat(records.dayEnds().firstDates()).isEmpty();
        reading.give(3, OutputRfqEvent.leg(51L, 78L, 9, 1, 25L));
        assertThat(read(0L)).extracting(Seen::position).containsExactly(3L);
    }

    @Test
    @DisplayName("a release lets go of the records at and before it only, once")
    void aReleaseLetsGoOnce() {
        records.start(() -> { });
        for (int i = 1; i <= 2_100; i++) {
            reading.give(i, OutputRfqEvent.leg(i, i, 9, 1, 1L));
        }
        records.release(0L);
        assertThat(records.held()).as("nothing at or before 0").isEqualTo(2_100);
        records.release(2_000L);
        assertThat(records.held()).isEqualTo(100);
        records.release(1_500L);
        assertThat(records.held()).as("not again").isEqualTo(100);
        records.release(2_000L);
        assertThat(read(0L)).extracting(Seen::position).startsWith(2_001L).hasSize(100);
    }

    @Test
    @DisplayName("RFQ's source starts with the shards', and its markers let go of what settled dates read")
    void rfqsSourceStartsAndLetsGoAsRead() {
        EodConfiguration.Source source = new EodConfiguration.Source(records, records.dayEnds());
        int[] caughtUp = new int[1];
        EndOfDayConfiguration.startSources(new EodConfiguration.MatchingSources(List.of(), null),
                new EodConfiguration.RfqSettlementSource(source), () -> caughtUp[0]++);
        assertThat(reading.started).isTrue();
        EndOfDayConfiguration.startSources(null, null, () -> caughtUp[0]++);
        assertThat(caughtUp[0]).isZero();

        com.soliscode.market.eod.EodProcessor processor = org.mockito.Mockito.mock(
                com.soliscode.market.eod.EodProcessor.class);
        ShardDays days = org.mockito.Mockito.mock(ShardDays.class);
        EodConfiguration.letGoAsRead(processor, 2, source, days);
        reading.give(1, OutputRfqEvent.leg(50L, 77L, 9, 1, 25L));
        reading.give(2, OutputRfqEvent.cut(20260105L)); // no first settled date yet
        org.mockito.Mockito.when(days.firstSettled()).thenReturn(LocalDate.of(2026, 1, 5));
        org.mockito.Mockito.when(processor.letGoBefore(2, LocalDate.of(2026, 1, 6), LocalDate.of(2026, 1, 5)))
                .thenReturn(1L);
        reading.give(3, OutputRfqEvent.cut(20260106L));
        assertThat(records.held()).as("the first date's leg let go of").isZero();
        EodConfiguration.release(records, 3L);
    }

    @Test
    @DisplayName("a reader that stops makes the day ends fail, naming it")
    void aStoppedReaderFailsTheDayEnds() {
        records.start(() -> { });
        reading.failure = "behind";
        assertThat(records.watchOnce(reading)).isFalse();
        assertThatThrownBy(() -> records.dayEnds().awaitEnd(LocalDate.of(2026, 1, 5), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("behind");
        assertThat(RfqSettlementRecords.isWithoutAccount(0)).isFalse();
        assertThat(RfqSettlementRecords.isWithoutAccount(9)).isTrue();
    }
}
