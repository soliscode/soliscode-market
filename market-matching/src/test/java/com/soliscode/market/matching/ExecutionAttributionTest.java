/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0271 — a fill, and a bust of it, carry the instrument, side and account of their order, so
/// that settlement needs no order context to attribute them.
class ExecutionAttributionTest {

    private static final long BUYER = 11L;
    private static final long SELLER = 22L;

    @Test
    @DisplayName("each sides fill and bust carry that orders instrument side and account")
    void eachSidesFillAndBustCarryThatOrdersInstrumentSideAndAccount() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(BUYER, Side.BUY, 100L, 10L));
        venue.apply(order(SELLER, Side.SELL, 100L, 10L));

        long[] buyFill = fill(venue.eventsOf(BUYER));
        long[] sellFill = fill(venue.eventsOf(SELLER));
        assertThat(attribution(buyFill)).containsExactly(TestVenue.INSTRUMENT, Side.BUY.wireValue(), BUYER);
        assertThat(attribution(sellFill)).containsExactly(TestVenue.INSTRUMENT, Side.SELL.wireValue(), SELLER);

        venue.admin.onCommand(venue.instruments.lastSequence() + 1, new BustCommand(buyFill[8]));

        long[] buyBust = bust(venue.eventsOf(BUYER));
        long[] sellBust = bust(venue.eventsOf(SELLER));
        assertThat(attribution(buyBust)).containsExactly(TestVenue.INSTRUMENT, Side.BUY.wireValue(), BUYER);
        assertThat(attribution(sellBust)).containsExactly(TestVenue.INSTRUMENT, Side.SELL.wireValue(), SELLER);
    }

    private static long[] fill(final List<long[]> events) {
        return events.stream().filter(e -> e[2] == ExecType.FILL.wireValue()).findFirst().orElseThrow();
    }

    private static long[] bust(final List<long[]> events) {
        return events.stream().filter(e -> e[2] == ExecType.BUST_CANCEL.wireValue()).findFirst().orElseThrow();
    }

    private static long[] attribution(final long[] event) {
        return new long[] {event[9], event[10], event[11]};
    }

    private static MutableMatchingCommand order(final long orderId, final Side side, final long price,
            final long qty) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(TestVenue.INSTRUMENT).orderId(orderId).side(side.wireValue())
                .orderType(OrderType.LIMIT.wireValue()).price(price).quantity(qty).accountId((int) orderId)
                .firmId((int) orderId);
    }

    /// An admin `BUST_TRADE` of one fill.
    private record BustCommand(long fillId) implements AdminCommand {
        @Override public int commandType() { return AdminCommandType.BUST_TRADE.wireValue(); }
        @Override public int sessionId() { return 0; }
        @Override public int instrumentId() { return 0; }
        @Override public int firmId() { return 0; }
        @Override public int accountId() { return 0; }
        @Override public long parameter() { return 0L; }
        @Override public long correlationId() { return 0L; }
    }
}
