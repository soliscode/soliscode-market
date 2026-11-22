/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0247 (Feature 029 Rule EOD-2) — an `EOD_CUT` puts one marker into the matching event stream,
/// after every event of the commands before it, with the business date and its own sequence number;
/// it changes nothing in the book, and a replay of the command log does not emit it again.
class EodCutMarkerTest {

    private static final long DATE = 20260105L;

    @Test
    @DisplayName("an eod cut emits one marker after the events before it with its date and sequence number")
    void anEodCutEmitsOneMarkerAfterTheEventsBeforeItWithItsDateAndSequenceNumber() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.instruments.getOrCreate(2);
        venue.apply(order(11L, Side.BUY));
        venue.apply(eodCut());
        long seqNo = venue.instruments.lastSequence();

        List<long[]> markers = markers(venue);
        assertThat(markers).as("one marker however many instruments").hasSize(1);
        long[] marker = markers.get(0);
        assertThat(marker[1]).as("no order").isZero();
        assertThat(marker[3]).as("the business date").isEqualTo(DATE);
        assertThat(marker[6]).as("the command's sequence number").isEqualTo(seqNo);
        assertThat(venue.events.indexOf(marker)).as("after the order's events").isEqualTo(venue.events.size() - 1);
        assertThat(venue.instruments.processor(0)).as("no instrument 0 created").isNull();
        assertThat(venue.eventsOf(11L)).as("the order is untouched").hasSize(1);
    }

    @Test
    @DisplayName("a replayed eod cut emits nothing")
    void aReplayedEodCutEmitsNothing() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.instruments.setRecoveryMode(true);
        venue.apply(eodCut());
        venue.instruments.setRecoveryMode(false);
        assertThat(markers(venue)).isEmpty();
    }

    @Test
    @DisplayName("an eod cut reaches every shard")
    void anEodCutReachesEveryShard() {
        assertThat(MatchingInstruments.isVenueWide(eodCut())).isTrue();
        assertThat(MatchingInstruments.affects(eodCut(), 7)).isTrue();
    }

    private static List<long[]> markers(final TestVenue venue) {
        return venue.events.stream().filter(e -> e[0] == EventType.EOD_CUT.wireValue()).toList();
    }

    private static MutableMatchingCommand eodCut() {
        return new MutableMatchingCommand().commandType(CommandType.EOD_CUT.wireValue()).price(DATE);
    }

    private static MutableMatchingCommand order(final long orderId, final Side side) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(TestVenue.INSTRUMENT).orderId(orderId).side(side.wireValue())
                .orderType(OrderType.LIMIT.wireValue()).price(100L).quantity(10L).accountId(1).firmId(1);
    }
}
