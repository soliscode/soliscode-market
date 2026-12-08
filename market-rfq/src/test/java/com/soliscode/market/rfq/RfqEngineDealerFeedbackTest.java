/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0314 (RQ-14, Feature 011 design "What losing dealers learn"): what each losing dealer is told
/// when an RFQ trades, under each dealer-feedback level: who the cover is (Rule BX-3), the traded
/// price under BEST, dealers with no quote, dealers that are done, and the level an RFQ keeps.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineDealerFeedbackTest {

    private static final int REQUESTER = 1;
    private static final int D2 = 20;
    private static final int D3 = 30;
    private static final int D5 = 50;
    /// Invited everywhere, never quotes.
    private static final int D7 = 70;
    private static final int TRADED_AWAY = 300;
    private static final int NONE = 301;
    private static final int COVER = 302;
    private static final int BEST = 303;
    private static final int POOL = 4;
    private static final int WINDOW_SECONDS = 60;
    private static final long START = 1_800_000_000_000L;
    private static final String DONE_AWAY_TEXT = "Done away";

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final CapturingRfqEventPublisher publisher = new CapturingRfqEventPublisher();
    private final RfqProcessorPool pool = new RfqProcessorPool(POOL, 8, new QuoteTypeEnforcer(false, 1));
    private final CapturingTransport timers = new CapturingTransport();
    private final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
    private final Policy policy = new Policy();
    private TestRfqEngine engine = engine(false);

    private TestRfqEngine engine(final boolean autoBest) {
        int[] every = {D2, D3, D5, D7};
        Map<Integer, int[]> lists = new HashMap<>();
        for (final int instrument : new int[] {TRADED_AWAY, NONE, COVER, BEST}) {
            lists.put(instrument, every);
        }
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(WINDOW_SECONDS, null, clock), new BestPriceStrategy(),
                new DealerRouter(lists, every), RfqTradeReporter.none(), null, timerPublisher,
                new QuoteTypeEnforcer(false, 1), POOL, true, false, 0, autoBest ? 1 : 0, 0, 0, 120L, clock);
        e.setDealerPolicy(policy);
        return e;
    }

    private void request(final long rfqId, final int instrument, final int side) {
        engine.onCommand(TestRfqCommand.quoteRequest(rfqId, REQUESTER, instrument, side, 100L));
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer) {
        quote(rfqId, dealer, quoteId, bid, offer, 1);
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer,
                       final int quoteType) {
        TestRfqCommand q = TestRfqCommand.quote(rfqId, dealer, quoteId, bid, offer, 100L, quoteType);
        q.dealerId = dealer;
        engine.onCommand(q);
    }

    private void hit(final long rfqId, final long quoteId) {
        engine.onCommand(TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId));
    }

    private void pass(final long rfqId, final int dealer) {
        TestRfqCommand p = new TestRfqCommand();
        p.commandType = 6; // dealer pass
        p.sessionId = dealer;
        p.rfqId = rfqId;
        engine.onCommand(p);
    }

    /// A buy on `instrument`: D2 offers 101, D3 102, D5 103; D7 never quotes; the requester hits D2.
    private void buyAndHitTheBest(final long rfqId, final int instrument) {
        request(rfqId, instrument, 0);
        quote(rfqId, D2, 1L, 0L, 101L);
        quote(rfqId, D3, 2L, 0L, 102L);
        quote(rfqId, D5, 3L, 0L, 103L);
        hit(rfqId, 1L);
    }

    private List<CapturedEvent> to(final int dealer, final String method) {
        return publisher.eventsByMethod(method).stream().filter(e -> e.targetSessionId() == dealer).toList();
    }

    /// The QuoteStatusReports 6 (Removed from Market) the dealer was sent about its quotes.
    private List<CapturedEvent> removalsTo(final int dealer) {
        return to(dealer, "QuoteStatusUpdate").stream().filter(e -> e.status() == 6).toList();
    }

    /// The one QuoteResponse the dealer was told the outcome with.
    private CapturedEvent noticeTo(final int dealer) {
        return to(dealer, "DealerNotice").stream().filter(e -> e.status() == 4 || e.status() == 5)
                .reduce((a, b) -> {
                    throw new AssertionError("two notices to " + dealer);
                })
                .orElseThrow(() -> new AssertionError("no notice to " + dealer));
    }

    private void assertNotice(final int dealer, final long quoteId, final int respType, final long price,
                              final String text) {
        CapturedEvent notice = noticeTo(dealer);
        assertThat(notice.quoteId()).as("the dealer's own quote").isEqualTo(quoteId);
        assertThat(notice.status()).as("QuoteRespType").isEqualTo(respType);
        assertThat(notice.price()).as("the price").isEqualTo(price);
        assertThat(notice.text()).isEqualTo(text);
        assertThat(notice.counterpartyId()).as("no one named").isZero();
    }

    @Test
    @DisplayName("traded away tells every losing dealer done away with no price")
    void tradedAwayTellsEveryLosingDealerDoneAwayWithNoPrice() {
        buyAndHitTheBest(11L, TRADED_AWAY);

        assertNotice(D3, 2L, 5, 0L, DONE_AWAY_TEXT);
        assertNotice(D5, 3L, 5, 0L, DONE_AWAY_TEXT);
        assertThat(to(D2, "DealerNotice")).as("the winner").isEmpty();
        assertThat(to(D7, "DealerRfqEnded")).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(6);
            assertThat(e.text()).isEqualTo(DONE_AWAY_TEXT);
        });
    }

    @Test
    @DisplayName("none tells a losing dealer with a quote only that it was removed and one without nothing")
    void noneTellsALosingDealerWithAQuoteOnlyThatItWasRemovedAndOneWithoutNothing() {
        buyAndHitTheBest(11L, NONE);

        assertThat(publisher.eventsByMethod("DealerNotice")).isEmpty();
        for (final int dealer : new int[] {D3, D5}) {
            assertThat(removalsTo(dealer)).singleElement().satisfies(e -> assertThat(e.text()).isEmpty());
        }
        assertThat(to(D7, "DealerRfqEnded")).isEmpty();
        assertThat(removalsTo(D7)).isEmpty();
    }

    @Test
    @DisplayName("cover tells the second best it was the cover and the others done away with no price")
    void coverTellsTheSecondBestItWasTheCoverAndTheOthersDoneAwayWithNoPrice() {
        buyAndHitTheBest(11L, COVER);

        assertNotice(D3, 2L, 4, 0L, "Cover");
        assertNotice(D5, 3L, 5, 0L, DONE_AWAY_TEXT);
        assertThat(to(D7, "DealerRfqEnded")).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(DONE_AWAY_TEXT));
    }

    @Test
    @DisplayName("best tells the cover and the others with the traded price")
    void bestTellsTheCoverAndTheOthersWithTheTradedPrice() {
        buyAndHitTheBest(11L, BEST);

        assertNotice(D3, 2L, 4, 101L, "Cover");
        assertNotice(D5, 3L, 5, 101L, DONE_AWAY_TEXT);
        assertThat(to(D7, "DealerRfqEnded")).singleElement().satisfies(e -> assertThat(e.price()).isZero());
    }

    @Test
    @DisplayName("when the requester accepts a quote that is not the best the best is the cover")
    void whenTheRequesterAcceptsAQuoteThatIsNotTheBestTheBestIsTheCover() {
        request(11L, BEST, 0);
        quote(11L, D2, 1L, 0L, 101L);
        quote(11L, D3, 2L, 0L, 102L);
        quote(11L, D5, 3L, 0L, 103L);
        hit(11L, 2L);

        assertNotice(D2, 1L, 4, 102L, "Cover");
        assertNotice(D5, 3L, 5, 102L, DONE_AWAY_TEXT);
    }

    @Test
    @DisplayName("on a sell the cover is the best other bid")
    void onASellTheCoverIsTheBestOtherBid() {
        request(11L, COVER, 1);
        quote(11L, D2, 1L, 99L, 0L);
        quote(11L, D3, 2L, 97L, 0L);
        quote(11L, D5, 3L, 98L, 0L);
        hit(11L, 1L);

        assertNotice(D5, 3L, 4, 0L, "Cover");
        assertNotice(D3, 2L, 5, 0L, DONE_AWAY_TEXT);
    }

    @Test
    @DisplayName("a two-way request sold is covered by the best other bid, and bought by the best other offer")
    void aTwoWayRequestsCoverIsOnTheSideTheRequesterTook() {
        // T-0312 (RQ-12): the requester sells, hitting D2's bid.
        request(11L, BEST, 2);
        quote(11L, D2, 1L, 99L, 101L);
        quote(11L, D3, 2L, 97L, 100L);          // the best offer, but the requester sells
        quote(11L, D5, 3L, 98L, 104L);
        engine.onCommand(TestRfqCommand.hitLift(11L, REQUESTER, 1L, RfqCommand.RESPONSE_SIDE_SELL));

        assertNotice(D5, 3L, 4, 99L, "Cover");
        assertNotice(D3, 2L, 5, 99L, DONE_AWAY_TEXT);
        assertThat(noticeTo(D5).side()).as("under BEST the price goes with the side traded: sell").isEqualTo(1);
        assertThat(noticeTo(D3).side()).isEqualTo(1);

        // The requester buys, lifting D3's offer: the cover is the best other offer.
        publisher.events().clear();
        request(12L, BEST, 2);
        quote(12L, D2, 4L, 99L, 101L);
        quote(12L, D3, 5L, 97L, 100L);
        quote(12L, D5, 6L, 98L, 104L);
        engine.onCommand(TestRfqCommand.hitLift(12L, REQUESTER, 5L, RfqCommand.RESPONSE_SIDE_BUY));

        assertNotice(D2, 4L, 4, 100L, "Cover");
        assertNotice(D5, 6L, 5, 100L, DONE_AWAY_TEXT);
        assertThat(noticeTo(D2).side()).as("buy").isZero();
    }

    @Test
    @DisplayName("of two quotes at the same price the one received first is the cover")
    void ofTwoQuotesAtTheSamePriceTheOneReceivedFirstIsTheCover() {
        request(11L, COVER, 0);
        quote(11L, D2, 1L, 0L, 101L);
        quote(11L, D5, 3L, 0L, 102L);
        now.addAndGet(1_000L);
        quote(11L, D3, 2L, 0L, 102L);
        hit(11L, 1L);

        assertNotice(D5, 3L, 4, 0L, "Cover");
        assertNotice(D3, 2L, 5, 0L, DONE_AWAY_TEXT);
    }

    @Test
    @DisplayName("an indicative quote is never the cover and with no other firm quote every loser is told done away")
    void anIndicativeQuoteIsNeverTheCoverAndWithNoOtherFirmQuoteEveryLoserIsToldDoneAway() {
        TestRfqCommand r = TestRfqCommand.quoteRequest(11L, REQUESTER, BEST, 0, 100L);
        r.quoteType = 0; // indicative quotes welcome
        engine.onCommand(r);
        quote(11L, D2, 1L, 0L, 101L);
        quote(11L, D3, 2L, 0L, 100L, 0);        // indicative, the best price
        hit(11L, 1L);

        assertNotice(D3, 2L, 5, 101L, DONE_AWAY_TEXT);
    }

    @Test
    @DisplayName("a dealer that passed is told nothing more and is not the cover")
    void aDealerThatPassedIsToldNothingMoreAndIsNotTheCover() {
        request(11L, COVER, 0);
        quote(11L, D2, 1L, 0L, 101L);
        quote(11L, D3, 2L, 0L, 102L);
        quote(11L, D5, 3L, 0L, 103L);
        pass(11L, D3);
        hit(11L, 1L);

        assertThat(to(D3, "DealerNotice").stream().filter(e -> e.status() == 4 || e.status() == 5)).isEmpty();
        assertNotice(D5, 3L, 4, 0L, "Cover");
    }

    @Test
    @DisplayName("an rfq keeps the level it opened under")
    void anRfqKeepsTheLevelItOpenedUnder() {
        request(11L, COVER, 0);
        policy.override = RfqDealerFeedback.NONE;
        quote(11L, D2, 1L, 0L, 101L);
        quote(11L, D3, 2L, 0L, 102L);
        hit(11L, 1L);

        assertNotice(D3, 2L, 4, 0L, "Cover");
    }

    @Test
    @DisplayName("the lines of a list may have different levels and each is told its own way")
    void theLinesOfAListMayHaveDifferentLevelsAndEachIsToldItsOwnWay() {
        TestRfqCommand list = TestRfqCommand.quoteList(10L, REQUESTER);
        list.line(11L, COVER, 0, 100L);
        list.line(12L, NONE, 0, 100L);
        engine.onCommand(list);
        quote(11L, D2, 1L, 0L, 101L);
        quote(11L, D3, 2L, 0L, 102L);
        quote(12L, D2, 3L, 0L, 101L);
        quote(12L, D3, 4L, 0L, 102L);
        hit(11L, 1L);
        hit(12L, 3L);

        assertNotice(D3, 2L, 4, 0L, "Cover");
        assertThat(removalsTo(D3)).singleElement().satisfies(e -> assertThat(e.quoteId()).isEqualTo(4L));
    }

    @Test
    @DisplayName("auto best tells the losers as an acceptance does")
    void autoBestTellsTheLosersAsAnAcceptanceDoes() {
        engine = engine(true);
        request(11L, BEST, 0);
        quote(11L, D2, 1L, 0L, 101L);
        quote(11L, D3, 2L, 0L, 102L);
        quote(11L, D5, 3L, 0L, 103L);

        closeQuoting();

        assertNotice(D3, 2L, 4, 101L, "Cover");
        assertNotice(D5, 3L, 5, 101L, DONE_AWAY_TEXT);
    }

    /// Design review: AUTO_BEST passes over the best quote when the dealer's limits refuse its trade;
    /// under KEEP_QUOTE that quote stays live and is the cover, told a price worse than its own.
    @Test
    @DisplayName("auto best passing over the best quote for its dealers limits makes it the cover")
    void autoBestPassingOverTheBestQuoteForItsDealersLimitsMakesItTheCover() {
        engine = engine(true);
        engine.setRiskCheck(new RefuseDealer(D2), false);
        request(11L, BEST, 0);
        quote(11L, D2, 1L, 0L, 101L);
        quote(11L, D3, 2L, 0L, 102L);
        quote(11L, D5, 3L, 0L, 103L);

        closeQuoting();

        assertThat(publisher.eventsByMethod("TradeExecuted"))
                .allSatisfy(e -> assertThat(e.price()).isEqualTo(102L));
        assertNotice(D2, 1L, 4, 102L, "Cover");
        assertNotice(D5, 3L, 5, 102L, DONE_AWAY_TEXT);
    }

    private void closeQuoting() {
        long at = START + WINDOW_SECONDS * 1000L;
        now.set(at);
        timers.sent().clear();
        timerPublisher.fireExpired(at);
        for (final RfqCommand timer : timers.sent().toArray(new RfqCommand[0])) {
            engine.onCommand(timer);
        }
    }

    /// A risk check refusing every trade with one dealer for the dealer's limits.
    private static final class RefuseDealer implements RfqRiskCheck {
        private final int dealer;

        RefuseDealer(final int dealerArg) {
            this.dealer = dealerArg;
        }

        @Override
        public int check(final int instrumentId, final int requesterId, final int requesterFirmId,
                         final int requesterAccountId, final int requesterSide, final int dealerId,
                         final int dealerAccountId, final long price, final long quantity) {
            return dealerId == dealer ? DEALER_LIMIT : PASS;
        }

        @Override
        public String refusal() {
            return "Dealer limit";
        }

        @Override
        public boolean dealerBlocked(final int dealerId, final int dealerAccountId) {
            return false;
        }

        @Override
        public void executing(final long tradeId, final int instrumentId, final int requesterAccountId,
                              final int requesterSide, final int dealerAccountId, final long price,
                              final long quantity) {
            // nothing counted
        }
    }

    /// Every dealer its own dealer firm; the level by instrument, or the override once set.
    private static final class Policy implements DealerPolicy {
        @Nullable RfqDealerFeedback override;

        @Override public int firmOf(final int dealerId) { return dealerId / 10; }
        @Override public boolean isDealerFirm(final int firmId) { return true; }
        @Override public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) { return true; }
        @Override public int minDealers(final int instrumentId) { return 1; }
        @Override public int maxDealers(final int instrumentId) { return Integer.MAX_VALUE; }
        @Override public boolean singleDealerWindow(final int instrumentId) { return false; }

        @Override
        public RfqDealerFeedback dealerFeedback(final int instrumentId) {
            if (override != null) {
                return override;
            }
            return switch (instrumentId) {
                case NONE -> RfqDealerFeedback.NONE;
                case COVER -> RfqDealerFeedback.COVER;
                case BEST -> RfqDealerFeedback.BEST;
                default -> RfqDealerFeedback.TRADED_AWAY;
            };
        }
    }
}
