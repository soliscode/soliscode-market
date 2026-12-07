/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0523 (ADR 061, section 2): a `CLOSE_DAY` is decided by the shard's day state. A date after the
/// closed one cancels every instrument's Day orders once and closes every date up to it; a date at or
/// before it changes nothing; a start on a shard that never closed a date is its starting point. One
/// `DAY_CLOSED` answers each, after the events before it, and a replay emits none.
@Tag("unit")
class CloseDayTest {

    private static final int FIRST = TestVenue.INSTRUMENT;
    private static final int SECOND = 2;
    private static final long MON = 20260105L;
    private static final long THU = 20260108L;
    private static final long ID = 77L;

    @Test
    @DisplayName("a close cancels every instrument's day orders and answers once with closed")
    void aCloseCancelsEveryInstrumentsDayOrdersAndAnswersOnceWithClosed() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(MON, false, ID));
        long seqNo = venue.instruments.lastSequence();

        List<long[]> answers = answers(venue);
        assertThat(answers).as("one record however many instruments").hasSize(1);
        long[] answer = answers.get(0);
        assertThat(answer[2]).as("outcome").isEqualTo(DayClose.CLOSED);
        assertThat(answer[3]).as("the command's date").isEqualTo(MON);
        assertThat(answer[4]).as("closed date after").isEqualTo(MON);
        assertThat(answer[7]).as("closed date before").isZero();
        assertThat(answer[8]).as("the venue command id").isEqualTo(ID);
        assertThat(answer[6]).as("the command's sequence number").isEqualTo(seqNo);
        assertThat(answer[1]).as("first close date").isEqualTo(MON);
        assertThat(venue.events.indexOf(answer)).as("after the cancels").isEqualTo(venue.events.size() - 1);
        assertThat(cancelled(venue, 11L)).as("Day order cancelled").isTrue();
        assertThat(cancelled(venue, 21L)).as("other instrument's Day order cancelled").isTrue();
        assertThat(cancelled(venue, 12L)).as("GTC order kept").isFalse();
        assertThat(cancelled(venue, 13L)).as("GTD order kept").isFalse();
    }

    @Test
    @DisplayName("the same date again, with or without a new id, cancels nothing and answers already")
    void theSameDateAgainCancelsNothingAndAnswersAlready() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(MON, false, ID));
        venue.apply(order(31L, FIRST, TimeInForce.DAY));
        venue.apply(closeDay(MON, false, ID));
        venue.apply(closeDay(MON, false, ID + 1));

        List<long[]> answers = answers(venue);
        assertThat(answers).hasSize(3);
        assertThat(answers.get(1)[2]).isEqualTo(DayClose.ALREADY);
        assertThat(answers.get(2)[2]).isEqualTo(DayClose.ALREADY);
        assertThat(answers.get(2)[4]).as("the shard's closed date").isEqualTo(MON);
        assertThat(cancelled(venue, 31L)).as("the next day's Day order stays").isFalse();
        assertThat(venue.events.stream().filter(e -> e[1] == 11L && e[2] == ExecType.CANCELLED.wireValue()))
                .as("the first day's order cancelled once").hasSize(1);
    }

    @Test
    @DisplayName("an earlier date changes nothing")
    void anEarlierDateChangesNothing() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(THU, false, ID));
        venue.apply(order(31L, FIRST, TimeInForce.DAY));
        venue.apply(closeDay(MON, false, ID + 1));
        assertThat(answers(venue).get(1)[2]).isEqualTo(DayClose.ALREADY);
        assertThat(venue.instruments.day().closedDate()).isEqualTo(THU);
        assertThat(cancelled(venue, 31L)).isFalse();
    }

    @Test
    @DisplayName("a shard behind by several dates closes them all in one record that names both ends")
    void aShardBehindBySeveralDatesClosesThemAllInOneRecord() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(MON, false, ID));
        venue.apply(order(31L, FIRST, TimeInForce.DAY));
        venue.apply(closeDay(THU, false, ID + 1));

        long[] answer = answers(venue).get(1);
        assertThat(answer[2]).isEqualTo(DayClose.CLOSED);
        assertThat(answer[7]).as("from").isEqualTo(MON);
        assertThat(answer[4]).as("to").isEqualTo(THU);
        assertThat(answer[1]).as("first close date stays").isEqualTo(MON);
        assertThat(cancelled(venue, 31L)).isTrue();
    }

    @Test
    @DisplayName("a start on a new shard is its starting point and cancels nothing")
    void aStartOnANewShardIsItsStartingPointAndCancelsNothing() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(MON, true, ID));
        assertThat(answers(venue).get(0)[2]).isEqualTo(DayClose.STARTED);
        assertThat(answers(venue).get(0)[10]).as("the record says the command was a start").isEqualTo(1L);
        assertThat(cancelled(venue, 11L)).isFalse();
        DayState day = venue.instruments.day();
        assertThat(day.atStart()).isTrue();
        assertThat(day.startDate()).isEqualTo(MON);
        assertThat(day.firstClosedDate()).isZero();

        venue.apply(closeDay(MON, false, ID + 1));
        assertThat(answers(venue).get(1)[2]).as("already, at a starting point").isEqualTo(DayClose.ALREADY_AT_START);

        venue.apply(closeDay(THU, true, ID + 2));
        assertThat(answers(venue).get(2)[2]).as("a start after a start is a close").isEqualTo(DayClose.CLOSED);
        assertThat(cancelled(venue, 11L)).isTrue();
        assertThat(day.atStart()).isFalse();
        assertThat(day.startDate()).isEqualTo(MON);
        assertThat(day.firstClosedDate()).isEqualTo(THU);
    }

    @Test
    @DisplayName("a start on a shard that has closed a date is an ordinary close")
    void aStartOnAShardThatHasClosedADateIsAnOrdinaryClose() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(MON, false, ID));
        venue.apply(order(31L, FIRST, TimeInForce.DAY));
        venue.apply(closeDay(THU, true, ID + 1));
        assertThat(answers(venue).get(1)[2]).isEqualTo(DayClose.CLOSED);
        assertThat(cancelled(venue, 31L)).isTrue();
    }

    @Test
    @DisplayName("the test-only reset forgets the closed date")
    void theTestOnlyResetForgetsTheClosedDate() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(THU, false, ID));
        venue.apply(new MutableMatchingCommand().commandType(CommandType.RESET.wireValue()));
        assertThat(venue.instruments.day().closedDate()).isZero();
        venue.apply(order(31L, FIRST, TimeInForce.DAY));
        venue.apply(closeDay(MON, false, ID + 1));
        assertThat(answers(venue).get(1)[2]).isEqualTo(DayClose.CLOSED);
        assertThat(cancelled(venue, 31L)).isTrue();
    }

    @Test
    @DisplayName("a replayed close changes the state but emits nothing")
    void aReplayedCloseChangesTheStateButEmitsNothing() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.instruments.setRecoveryMode(true);
        venue.apply(closeDay(MON, false, ID));
        venue.instruments.setRecoveryMode(false);
        assertThat(answers(venue)).isEmpty();
        assertThat(venue.instruments.day().closedDate()).isEqualTo(MON);
    }

    @Test
    @DisplayName("the day state is in the venue snapshot")
    void theDayStateIsInTheVenueSnapshot() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(MON, true, ID));
        venue.apply(closeDay(THU, false, ID + 1));
        TestVenue restored = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        VenueSnapshots.restore(venue.canonical(), restored.instruments, null);
        DayState day = restored.instruments.day();
        assertThat(day.closedDate()).isEqualTo(THU);
        assertThat(day.atStart()).isFalse();
        assertThat(day.startDate()).isEqualTo(MON);
        assertThat(day.firstClosedDate()).isEqualTo(THU);
        restored.apply(closeDay(THU, false, ID + 2));
        assertThat(answers(restored).get(0)[2]).isEqualTo(DayClose.ALREADY);
    }

    @Test
    @DisplayName("a close reaches every shard and is not tapped by instrument")
    void aCloseReachesEveryShard() {
        assertThat(MatchingInstruments.isVenueWide(closeDay(MON, false, ID))).isTrue();
    }

    @Test
    @DisplayName("a close with no date is passed over")
    void aCloseWithNoDateIsPassedOver() {
        TestVenue venue = venueWithOrders();
        venue.apply(closeDay(0L, false, ID));
        assertThat(answers(venue)).isEmpty();
        assertThat(cancelled(venue, 11L)).isFalse();
    }

    private static boolean cancelled(final TestVenue venue, final long orderId) {
        return venue.eventsOf(orderId).stream().anyMatch(e -> e[2] == ExecType.CANCELLED.wireValue());
    }

    private static List<long[]> answers(final TestVenue venue) {
        return venue.events.stream().filter(e -> e[0] == EventType.DAY_CLOSED.wireValue()).toList();
    }

    private static TestVenue venueWithOrders() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.instruments.getOrCreate(SECOND);
        venue.apply(order(11L, FIRST, TimeInForce.DAY));
        venue.apply(order(12L, FIRST, TimeInForce.GTC));
        venue.apply(order(13L, FIRST, TimeInForce.GTD));
        venue.apply(order(21L, SECOND, TimeInForce.DAY));
        return venue;
    }

    private static MutableMatchingCommand closeDay(final long date, final boolean start, final long id) {
        return new MutableMatchingCommand().commandType(CommandType.CLOSE_DAY.wireValue()).price(date)
                .quantity(start ? 1L : 0L).orderId(id);
    }

    private static MutableMatchingCommand order(final long orderId, final int instrumentId, final TimeInForce tif) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId).side(0).orderType(OrderType.LIMIT.wireValue())
                .price(90_0000L + orderId).quantity(10L).timeInForce(tif.wireValue())
                .accountId((int) orderId).firmId((int) orderId);
    }
}
