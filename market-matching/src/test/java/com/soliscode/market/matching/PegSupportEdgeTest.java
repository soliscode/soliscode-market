/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PegType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 025 peg orders at their edges: the reference prices, a book with no room for a level
/// at the pegged price (T-0222), a replace that fills the peg in full or changes its type while it
/// waits dormant, and the peg index's swap-remove.
@Tag("unit")
class PegSupportEdgeTest {

    private static final byte BUY = 0;

    // ---- reference prices ----

    @Test
    @DisplayName("an order with no peg type has no pegged price and a last peg needs a trade")
    void anOrderWithNoPegTypeHasNoPeggedPriceAndALastPegNeedsATrade() {
        TestVenue venue = pegVenue(EngineFixtures.defaultEngine());
        OrderState none = new OrderState().side(BUY).pegType(PegType.NONE.wireValue());
        OrderState last = new OrderState().side(BUY).pegType(PegType.LAST_PEG.wireValue());

        assertThat(PegSupport.computeEffectivePrice(venue.processor(), none, 100L, 110L))
                .isEqualTo(PegSupport.PRICE_ABSENT);
        assertThat(PegSupport.computeEffectivePrice(venue.processor(), last, 100L, 110L))
                .as("nothing has traded yet").isEqualTo(PegSupport.PRICE_ABSENT);

        venue.apply(MatchingCommandFixtures.limitSell(1L, 104L, 1));
        venue.apply(MatchingCommandFixtures.limitBuy(2L, 104L, 1));

        assertThat(PegSupport.computeEffectivePrice(venue.processor(), last, 100L, 110L)).isEqualTo(104L);
    }

    @Test
    @DisplayName("a bid ask or market peg has no pegged price while its reference side is empty")
    void aBidAskOrMarketPegHasNoPeggedPriceWhileItsReferenceSideIsEmpty() {
        TestVenue venue = pegVenue(EngineFixtures.defaultEngine());
        long absent = Long.MIN_VALUE;

        assertThat(price(venue, PegType.BID_PEG, BUY, absent, 110L)).isEqualTo(PegSupport.PRICE_ABSENT);
        assertThat(price(venue, PegType.ASK_PEG, BUY, 100L, absent)).isEqualTo(PegSupport.PRICE_ABSENT);
        assertThat(price(venue, PegType.MARKET_PEG, BUY, 100L, absent)).isEqualTo(PegSupport.PRICE_ABSENT);
        assertThat(price(venue, PegType.MARKET_PEG, (byte) 1, absent, 110L)).isEqualTo(PegSupport.PRICE_ABSENT);
        assertThat(price(venue, PegType.MID_PEG, BUY, 100L, absent)).isEqualTo(PegSupport.PRICE_ABSENT);
        assertThat(price(venue, PegType.ASK_PEG, BUY, 100L, 110L)).isEqualTo(110L);
        assertThat(price(venue, PegType.MARKET_PEG, (byte) 1, 100L, 110L)).isEqualTo(100L);
    }

    // ---- no room for a level at the pegged price ----

    @Test
    @DisplayName("a new peg whose pegged price needs a level the book cannot create waits dormant")
    void aNewPegWhosePeggedPriceNeedsALevelTheBookCannotCreateWaitsDormant() {
        TestVenue venue = pegVenue(EngineFixtures.engineWithLevelLimit(3));
        venue.apply(MatchingCommandFixtures.limitBuy(1L, 100L, 10));
        venue.apply(MatchingCommandFixtures.limitSell(2L, 110L, 10));
        venue.apply(MatchingCommandFixtures.limitBuy(3L, 90L, 10)); // the third and last level

        venue.apply(peg(4L, PegType.MID_PEG, 90L)); // joins level 90; its pegged price 105 needs a fourth

        OrderState state = venue.processor().orderManager.getState(4L);
        assertThat(state.isDormant()).isTrue();
        assertThat(venue.processor().dormantPegList.get(4L).dormancyReason())
                .isEqualTo(DormantEntry.PRICE_LEVEL_LIMIT);
        assertThat(venue.engine().bids().orderCount()).as("only the plain orders rest").isEqualTo(2);
    }

    @Test
    @DisplayName("a dormant peg stays dormant when its reference comes back but the book has no level for it")
    void aDormantPegStaysDormantWhenItsReferenceComesBackButTheBookHasNoLevelForIt() {
        TestVenue venue = pegVenue(EngineFixtures.engineWithLevelLimit(3));
        venue.apply(MatchingCommandFixtures.limitBuy(1L, 100L, 10));
        venue.apply(MatchingCommandFixtures.limitBuy(2L, 90L, 10));
        venue.apply(peg(3L, PegType.MID_PEG, 90L)); // no ask: dormant
        assertThat(venue.processor().orderManager.getState(3L).isDormant()).isTrue();

        venue.apply(MatchingCommandFixtures.limitSell(4L, 110L, 10)); // the last level: a mid of 105

        assertThat(venue.processor().orderManager.getState(3L).isDormant()).isTrue();
        assertThat(venue.engine().bids().orderCount()).isEqualTo(2);
        assertThat(venue.engine().bids().bestPrice()).isEqualTo(100L);
    }

    // ---- replaces ----

    @Test
    @DisplayName("a peg replace that fills in full leaves the peg index")
    void aPegReplaceThatFillsInFullLeavesThePegIndex() {
        TestVenue venue = pegVenue(EngineFixtures.defaultEngine());
        venue.apply(MatchingCommandFixtures.limitBuy(1L, 100L, 10));
        venue.apply(MatchingCommandFixtures.limitSell(2L, 110L, 10));
        venue.apply(peg(3L, PegType.BID_PEG, 100L));
        int bidPegs = PegSupport.resolveSubArrayIndex(PegType.BID_PEG.wireValue(), BUY);
        assertThat(venue.processor().pegIndexSizes[bidPegs]).isEqualTo(1);

        venue.apply(MatchingCommandFixtures.cancelReplace(3L, 110L, 5)); // crosses the ask: filled

        assertThat(venue.fills(3L)).isEqualTo(5L);
        assertThat(venue.processor().orderManager.getState(3L)).isNull();
        assertThat(venue.processor().pegIndexSizes[bidPegs]).isZero();
    }

    @Test
    @DisplayName("a dormant mid peg replaced as a bid peg rests at the best bid")
    void aDormantMidPegReplacedAsABidPegRestsAtTheBestBid() {
        TestVenue venue = pegVenue(EngineFixtures.defaultEngine());
        venue.apply(MatchingCommandFixtures.limitBuy(1L, 100L, 10));
        venue.apply(peg(2L, PegType.MID_PEG, 95L)); // no ask: dormant
        assertThat(venue.processor().orderManager.getState(2L).isDormant()).isTrue();

        venue.apply(MatchingCommandFixtures.cancelReplace(2L, 95L, 5).pegType(PegType.BID_PEG.wireValue()));

        OrderState state = venue.processor().orderManager.getState(2L);
        assertThat(state.isDormant()).isFalse();
        assertThat(state.price()).isEqualTo(100L);
        assertThat(venue.processor().dormantPegList.contains(2L)).isFalse();
        assertThat(venue.processor().pegIndexSizes[PegSupport.resolveSubArrayIndex(PegType.BID_PEG.wireValue(), BUY)])
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a dormant peg replaced to a price that fills it in full leaves nothing behind")
    void aDormantPegReplacedToAPriceThatFillsItInFullLeavesNothingBehind() {
        TestVenue venue = pegVenue(EngineFixtures.defaultEngine());
        venue.apply(MatchingCommandFixtures.limitSell(1L, 110L, 10));
        venue.apply(peg(2L, PegType.BID_PEG, 100L)); // no bid to peg to: dormant
        assertThat(venue.processor().orderManager.getState(2L).isDormant()).isTrue();

        venue.apply(MatchingCommandFixtures.cancelReplace(2L, 110L, 5));

        assertThat(venue.fills(2L)).isEqualTo(5L);
        assertThat(venue.processor().orderManager.getState(2L)).isNull();
        assertThat(venue.processor().dormantPegList.contains(2L)).isFalse();
        assertThat(venue.processor().dormantEntries.containsKey(2L)).isFalse();
        assertThat(venue.processor().pegIndexSizes[PegSupport.resolveSubArrayIndex(PegType.BID_PEG.wireValue(), BUY)])
                .isZero();
    }

    @Test
    @DisplayName("a dormant peg whose stored entry is gone is activated with a new entry of its leaves")
    void aDormantPegWhoseStoredEntryIsGoneIsActivatedWithANewEntryOfItsLeaves() {
        TestVenue venue = pegVenue(EngineFixtures.defaultEngine());
        venue.apply(peg(1L, PegType.BID_PEG, 100L)); // no bid to peg to: dormant
        InstrumentProcessor proc = venue.processor();
        OrderEntry stored = proc.dormantEntries.remove(1L);
        assertThat(stored).isNotNull();
        proc.matchingEngine.orderEntryPool().release(stored);

        venue.apply(MatchingCommandFixtures.limitBuy(2L, 100L, 10)); // the reference is back

        OrderState state = proc.orderManager.getState(1L);
        assertThat(state.isDormant()).isFalse();
        assertThat(state.price()).isEqualTo(100L);
        assertThat(venue.engine().bids().orderCount()).isEqualTo(2);
        venue.apply(MatchingCommandFixtures.limitSell(3L, 100L, 15)); // trades with both, oldest first
        assertThat(venue.fills(2L)).isEqualTo(10L);
        assertThat(venue.fills(1L)).as("the new entry carries the peg's leaves").isEqualTo(5L);
    }

    // ---- the peg index ----

    @Test
    @DisplayName("removing a peg from the index moves the last one into its slot")
    void removingAPegFromTheIndexMovesTheLastOneIntoItsSlot() {
        TestVenue venue = pegVenue(EngineFixtures.defaultEngine());
        venue.apply(MatchingCommandFixtures.limitBuy(1L, 100L, 10));
        venue.apply(peg(2L, PegType.BID_PEG, 100L));
        venue.apply(peg(3L, PegType.BID_PEG, 100L));
        InstrumentProcessor proc = venue.processor();
        int sub = PegSupport.resolveSubArrayIndex(PegType.BID_PEG.wireValue(), BUY);
        OrderState first = proc.orderManager.getState(2L);
        OrderState second = proc.orderManager.getState(3L);
        assertThat(first.pegIndexSlot()).isZero();

        PegSupport.pegIndexSwapRemove(proc, sub, first);

        assertThat(proc.pegIndexSizes[sub]).isEqualTo(1);
        assertThat(proc.pegIndex[sub][0]).isEqualTo(3L);
        assertThat(second.pegIndexSlot()).isZero();
        assertThat(first.pegIndexSlot()).isEqualTo(-1);

        PegSupport.pegIndexSwapRemove(proc, sub, first);   // no longer in the index
        PegSupport.pegIndexSwapRemove(proc, -1, second);   // no sub-array
        assertThat(proc.pegIndexSizes[sub]).isEqualTo(1);

        PegSupport.pegIndexSwapRemove(proc, sub, second);
        PegSupport.pegIndexSwapRemove(proc, sub, new OrderState().pegIndexSlot(0)); // an empty index
        assertThat(proc.pegIndexSizes[sub]).isZero();
    }

    // ---- helpers ----

    private static TestVenue pegVenue(final ClobMatchingEngine engine) {
        return new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE, engine, 64, true);
    }

    private static MutableMatchingCommand peg(final long orderId, final PegType type, final long price) {
        return MatchingCommandFixtures.limitBuy(orderId, price, 5).pegType(type.wireValue());
    }

    private static long price(final TestVenue venue, final PegType type, final byte side, final long bestBid,
            final long bestAsk) {
        OrderState state = new OrderState().side(side).pegType(type.wireValue());
        return PegSupport.computeEffectivePrice(venue.processor(), state, bestBid, bestAsk);
    }
}
