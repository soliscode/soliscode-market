/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0238 — `CANCEL_ALL_DAY` cancels the Day orders of every instrument, or of one instrument
/// when it is sent for that instrument's close. Orders that are not Day orders stay.
@Tag("unit")
class CancelAllDayScopeTest {

    private static final int FIRST = TestVenue.INSTRUMENT;
    private static final int SECOND = 2;
    private static final int CANCELLED = ExecType.CANCELLED.wireValue();

    @Test
    @DisplayName("sent for one instrument it cancels that instruments day orders only")
    void sentForOneInstrumentItCancelsThatInstrumentsDayOrdersOnly() {
        TestVenue venue = venueWithOrders();

        venue.apply(cancelAllDay().instrumentId(SECOND).quantity(MatchingInstruments.ONE_INSTRUMENT));

        assertThat(venue.execTypes(21L)).as("the second instrument's Day order").contains(CANCELLED);
        assertThat(venue.execTypes(22L)).as("its GTC order stays").doesNotContain(CANCELLED);
        assertThat(venue.execTypes(11L)).as("the first instrument's Day order stays").doesNotContain(CANCELLED);
    }

    @Test
    @DisplayName("sent for every instrument it cancels all day orders and no others")
    void sentForEveryInstrumentItCancelsAllDayOrdersAndNoOthers() {
        TestVenue venue = venueWithOrders();

        venue.apply(cancelAllDay());

        assertThat(venue.execTypes(11L)).contains(CANCELLED);
        assertThat(venue.execTypes(21L)).contains(CANCELLED);
        assertThat(venue.execTypes(12L)).as("good till cancel").doesNotContain(CANCELLED);
        assertThat(venue.execTypes(13L)).as("good till date").doesNotContain(CANCELLED);
        assertThat(venue.execTypes(22L)).doesNotContain(CANCELLED);
    }

    @Test
    @DisplayName("sent for an instrument that does not exist it does nothing")
    void sentForAnInstrumentThatDoesNotExistItDoesNothing() {
        TestVenue venue = venueWithOrders();

        venue.apply(cancelAllDay().instrumentId(99).quantity(MatchingInstruments.ONE_INSTRUMENT));

        assertThat(venue.execTypes(11L)).doesNotContain(CANCELLED);
        assertThat(venue.execTypes(21L)).doesNotContain(CANCELLED);
    }

    @Test
    @DisplayName("sent twice the second cancels nothing more")
    void sentTwiceTheSecondCancelsNothingMore() {
        TestVenue venue = venueWithOrders();
        venue.apply(cancelAllDay());
        int eventsAfterTheFirst = venue.events.size();

        venue.apply(cancelAllDay());

        assertThat(venue.events.stream().filter(e -> e[0] == 1).count())
                .isEqualTo(venue.events.subList(0, eventsAfterTheFirst).stream().filter(e -> e[0] == 1).count());
    }

    /// Two instruments. The first holds a Day (11), a GTC (12) and a GTD (13) order; the second
    /// a Day (21) and a GTC (22) order.
    private static TestVenue venueWithOrders() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.instruments.getOrCreate(SECOND);
        venue.apply(order(11L, FIRST, TimeInForce.DAY));
        venue.apply(order(12L, FIRST, TimeInForce.GTC));
        venue.apply(order(13L, FIRST, TimeInForce.GTD));
        venue.apply(order(21L, SECOND, TimeInForce.DAY));
        venue.apply(order(22L, SECOND, TimeInForce.GTC));
        return venue;
    }

    private static MutableMatchingCommand cancelAllDay() {
        return new MutableMatchingCommand().commandType(CommandType.CANCEL_ALL_DAY.wireValue());
    }

    /// A resting buy, each at its own price so that none trades.
    private static MutableMatchingCommand order(final long orderId, final int instrumentId, final TimeInForce tif) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId).side(0).orderType(OrderType.LIMIT.wireValue())
                .price(90_0000L + orderId).quantity(10L).timeInForce(tif.wireValue())
                .accountId((int) orderId).firmId((int) orderId);
    }
}
