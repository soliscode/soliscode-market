/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0234 — a trade made by an auction uncross is a trade like any other: no fill pair is
/// dropped however many there are, each has a fill id and can be busted, each is printed to
/// market data, the auction price becomes the last trade price, and stops it crosses trigger.
@Tag("unit")
class AuctionTradeTest {

    private static final int BUY = 0;
    private static final int SELL = 1;

    @Test
    @DisplayName("an uncross needing more than 512 fill pairs fills every matched order")
    void anUncrossNeedingMoreThan512FillPairsFillsEveryMatchedOrder() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE, null, 1024, false);
        collecting(venue);
        int sellers = 600;
        venue.apply(order(1, BUY, 105, sellers));
        for (int i = 0; i < sellers; i++) {
            venue.apply(order(100 + i, SELL, 100, 1));
        }

        uncross(venue);

        assertThat(venue.fills(1)).as("the buyer traded against every seller").isEqualTo(sellers);
        for (int i = 0; i < sellers; i++) {
            assertThat(venue.fills(100 + i)).as("seller %d", i).isEqualTo(1);
        }
        assertThat(venue.engine().bids().isEmpty()).isTrue();
        assertThat(venue.engine().asks().isEmpty()).isTrue();
        assertThat(venue.processor().orderManager.liveOrderCount()).isZero();
        assertThat(venue.state()).as("not halted over a book left crossed").isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("each fill pair has a fill id on both orders and can be busted")
    void eachFillPairHasAFillIdOnBothOrdersAndCanBeBusted() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        collecting(venue);
        venue.apply(order(1, BUY, 105, 10));
        venue.apply(order(2, SELL, 100, 4));
        venue.apply(order(3, SELL, 100, 6));

        uncross(venue);

        List<Long> buyerFillIds = fillIds(venue, 1);
        assertThat(buyerFillIds).hasSize(2).doesNotContain(0L).doesNotHaveDuplicates();
        assertThat(fillIds(venue, 2)).containsExactly(buyerFillIds.get(0));
        assertThat(fillIds(venue, 3)).containsExactly(buyerFillIds.get(1));
        assertThat(venue.admin.fillIndex().keySet()).as("recorded for bust and correction")
                .containsExactlyInAnyOrderElementsOf(buyerFillIds);

        venue.events.clear();
        venue.admin.onCommand(venue.instruments.lastSequence() + 1, new BustCommand(buyerFillIds.get(0)));

        assertThat(venue.events).as("the bust is reported to both sides").hasSize(2);
        assertThat(venue.events.stream().map(e -> e[1]).toList()).containsExactlyInAnyOrder(1L, 2L);
        assertThat(venue.admin.fillIndex().keySet()).containsExactly(buyerFillIds.get(1));
    }

    @Test
    @DisplayName("each fill pair is printed to market data")
    void eachFillPairIsPrintedToMarketData() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        List<long[]> prints = new ArrayList<>();
        venue.processor().setMatchingEventListener(new MatchingEventListener() {
            @Override
            public void onTrade(final int instrumentId, final long tradeId, final long price, final long quantity,
                    final boolean aggressorIsBuy, final long executionTimeNanos) {
                prints.add(new long[] {instrumentId, tradeId, price, quantity});
            }
        });
        collecting(venue);
        venue.apply(order(1, BUY, 105, 10));
        venue.apply(order(2, SELL, 100, 4));
        venue.apply(order(3, SELL, 100, 6));

        uncross(venue);

        long auctionPrice = venue.engine().lastTradePx();
        List<Long> ids = fillIds(venue, 1);
        assertThat(prints).containsExactly(
                new long[] {TestVenue.INSTRUMENT, ids.get(0), auctionPrice, 4},
                new long[] {TestVenue.INSTRUMENT, ids.get(1), auctionPrice, 6});
    }

    @Test
    @DisplayName("the auction price becomes the last trade price which a collar then uses")
    void theAuctionPriceBecomesTheLastTradePriceWhichACollarThenUses() {
        // A 1% collar around the last trade. A continuous trade at 100 comes first.
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE, engine, 64, false);
        venue.apply(order(1, SELL, 100, 1));
        venue.apply(order(2, BUY, 100, 1));
        assertThat(engine.lastTradePx()).isEqualTo(100);

        // The auction trades at 200.
        collecting(venue);
        venue.apply(order(3, BUY, 200, 5));
        venue.apply(order(4, SELL, 200, 5));
        uncross(venue);
        assertThat(engine.lastTradePx()).as("the auction price").isEqualTo(200);

        // An ask at 201 is within 1% of 200 and far outside 1% of 100.
        venue.apply(order(5, SELL, 201, 3));
        venue.apply(new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(TestVenue.INSTRUMENT).orderId(6).side(BUY)
                .orderType(OrderType.MARKET.wireValue()).quantity(3).accountId(6).firmId(6));

        assertThat(venue.fills(6)).as("the collar is centred on the auction price").isEqualTo(3);
    }

    @Test
    @DisplayName("a last peg entered after the uncross prices at the auction price")
    void aLastPegEnteredAfterTheUncrossPricesAtTheAuctionPrice() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE, null, 64, true);
        collecting(venue);
        venue.apply(order(1, BUY, 150, 5));
        venue.apply(order(2, SELL, 150, 5));
        uncross(venue);
        assertThat(venue.engine().lastTradePx()).isEqualTo(150);

        venue.apply(new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(TestVenue.INSTRUMENT).orderId(3).side(BUY).orderType(OrderType.LIMIT.wireValue())
                .price(160).quantity(5).accountId(3).firmId(3).pegType(PegType.LAST_PEG.wireValue()).pegOffset(0));

        OrderState peg = venue.processor().orderManager.getState(3);
        assertThat(peg).isNotNull();
        assertThat(peg.isDormant()).as("it has a reference price: the auction's").isFalse();
        assertThat(peg.price()).isEqualTo(150);
    }

    @Test
    @DisplayName("stops the auction price crossed are triggered after the uncross in continuous trading")
    void stopsTheAuctionPriceCrossedAreTriggeredAfterTheUncrossInContinuousTrading() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        // A buy stop at 120, entered in continuous trading with the market at 100.
        venue.apply(order(1, SELL, 100, 1));
        venue.apply(order(2, BUY, 100, 1));
        venue.apply(MatchingCommandFixtures.stopBuy(3, 120, 2));
        assertThat(venue.fills(3)).isZero();

        // The auction trades at 130, through the stop's trigger; an ask at 135 is left resting.
        collecting(venue);
        venue.apply(order(4, BUY, 130, 5));
        venue.apply(order(5, SELL, 130, 5));
        venue.apply(order(6, SELL, 135, 2));
        venue.events.clear();
        uncross(venue);

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.fills(3)).as("triggered, and matched as a market order in the new phase").isEqualTo(2);
        assertThat(venue.fills(6)).isEqualTo(2);
    }

    @Test
    @DisplayName("after a closing uncross no stop is triggered")
    void afterAClosingUncrossNoStopIsTriggered() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1, SELL, 100, 1));
        venue.apply(order(2, BUY, 100, 1));
        venue.apply(MatchingCommandFixtures.stopBuy(3, 120, 2));
        venue.apply(transition(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING));
        venue.apply(order(4, BUY, 130, 5));
        venue.apply(order(5, SELL, 130, 5));
        venue.events.clear();

        venue.apply(transition(TradingState.CLOSING_AUCTION, AuctionSubPhase.UNCROSSING));

        assertThat(venue.state()).isEqualTo(TradingState.CLOSED);
        assertThat(venue.eventsOf(3)).as("the stop is not triggered into a closed market").isEmpty();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static List<Long> fillIds(final TestVenue venue, final long orderId) {
        return venue.eventsOf(orderId).stream()
                .filter(e -> e[2] == ExecType.FILL.wireValue() || e[2] == ExecType.PARTIAL_FILL.wireValue())
                .map(e -> e[8]).toList();
    }

    private static void collecting(final TestVenue venue) {
        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING));
    }

    private static void uncross(final TestVenue venue) {
        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING));
    }

    private static MutableMatchingCommand order(final long orderId, final int side, final long price,
            final long qty) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(TestVenue.INSTRUMENT).orderId(orderId).side(side)
                .orderType(OrderType.LIMIT.wireValue()).price(price).quantity(qty)
                .accountId((int) orderId).firmId((int) orderId);
    }

    private static MutableMatchingCommand transition(final TradingState state, final AuctionSubPhase subPhase) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(TestVenue.INSTRUMENT).quantity(state.wireValue())
                .displayQuantity(subPhase.wireValue() + 1L);
    }

    /// A bust of one fill.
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
