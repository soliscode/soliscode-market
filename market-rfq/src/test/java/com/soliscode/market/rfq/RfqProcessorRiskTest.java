/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0308 (Feature 011 Rule RK, RQ-8): the engine checks both sides' risk before each trade. A refusal
/// answers the acceptance and nothing trades; a dealer that can't trade has its quotes withdrawn on
/// every open RFQ; a refusal for the dealer's limits keeps or withdraws the quote as configured; under
/// AUTO_BEST the best quote that passes trades, and with none the RFQ ends.
@Tag("unit")
class RfqProcessorRiskTest {

    private static final int REQUESTER = 1;
    private static final int OTHER_REQUESTER = 2;
    private static final int DEALER_A = 0x10000001;
    private static final int DEALER_B = 0x10000002;
    private static final int INSTRUMENT = 100;
    private static final long START = 1_800_000_000_000L;
    private static final int WINDOW_SECONDS = 30;
    private static final long QTY = 100L;
    private static final long OFFER_A = 100_000L;
    private static final long OFFER_B = 101_000L;
    private static final int ACCOUNT_A = 7;

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final CapturingRfqEventPublisher publisher = new CapturingRfqEventPublisher();
    private final CapturingTransport timers = new CapturingTransport();
    private final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
    private final RfqProcessorPool pool = new RfqProcessorPool(4, 8, new QuoteTypeEnforcer(false, 1));
    private final FakeRisk risk = new FakeRisk();
    private TestRfqEngine engine;

    /// A risk check whose verdicts the test sets per dealer.
    private final class FakeRisk implements RfqRiskCheck {
        final Map<Integer, Integer> verdictByDealer = new HashMap<>();
        final Set<Integer> blockedDealers = new HashSet<>();
        final List<long[]> executing = new ArrayList<>();
        final List<Integer> checkedSides = new ArrayList<>();
        final List<Integer> checkedFirms = new ArrayList<>();
        /// The fills already published when each trade was recorded in flight.
        final List<Integer> fillsPublishedBefore = new ArrayList<>();
        String requesterText = "Position limit exceeded";
        /// T-0312: the requester side refused for its limits, or -1 for none.
        int refuseSide = -1;
        private String last = "";

        @Override
        public int check(final int instrumentId, final int requesterId, final int requesterFirmId,
                         final int requesterAccountId, final int requesterSide, final int dealerId,
                         final int dealerAccountId, final long price, final long quantity) {
            checkedSides.add(requesterSide);
            checkedFirms.add(requesterFirmId);
            int verdict = requesterSide == refuseSide ? REQUESTER_LIMIT
                    : blockedDealers.contains(dealerId) ? DEALER_BLOCKED
                    : verdictByDealer.getOrDefault(dealerId, PASS);
            last = switch (verdict) {
                case REQUESTER_BLOCKED, REQUESTER_LIMIT -> requesterText;
                case DEALER_LIMIT -> DEALER_LIMIT_TEXT;
                case DEALER_BLOCKED -> DEALER_BLOCKED_TEXT;
                default -> "";
            };
            return verdict;
        }

        @Override
        public String refusal() {
            return last;
        }

        @Override
        public boolean dealerBlocked(final int dealerId, final int dealerAccountId) {
            return blockedDealers.contains(dealerId);
        }

        @Override
        public void executing(final long tradeId, final int instrumentId, final int requesterAccountId,
                              final int requesterSide, final int dealerAccountId, final long price,
                              final long quantity) {
            executing.add(new long[] {tradeId, instrumentId, requesterAccountId, requesterSide, dealerAccountId,
                price, quantity});
            fillsPublishedBefore.add(publisher.eventsByMethod("TradeExecuted").size());
        }
    }

    private TestRfqEngine engine(final boolean autoBest, final boolean withdrawOnDealerLimit) {
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(WINDOW_SECONDS, null, clock), new BestPriceStrategy(),
                new DealerRouter(Map.of(INSTRUMENT, new int[] {DEALER_A, DEALER_B}), new int[0]),
                RfqTradeReporter.none(), null, timerPublisher, new QuoteTypeEnforcer(false, 1), 4, true, false,
                0, autoBest ? 1 : 0, 0, 0, 120L, clock);
        e.setRiskCheck(risk, withdrawOnDealerLimit);
        return e;
    }

    private void open(final long rfqId, final int requester) {
        engine.onCommand(TestRfqCommand.quoteRequest(rfqId, requester, INSTRUMENT, 0 /* buy */, QTY));
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long offer) {
        TestRfqCommand q = TestRfqCommand.quote(rfqId, dealer, quoteId, offer - 1_000L, offer, QTY, 1);
        q.accountId = dealer == DEALER_A ? ACCOUNT_A : 0;
        engine.onCommand(q);
    }

    private void accept(final long rfqId, final int requester, final long quoteId) {
        engine.onCommand(TestRfqCommand.hitLift(rfqId, requester, quoteId));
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

    private List<CapturedEvent> fills() {
        return publisher.eventsByMethod("TradeExecuted");
    }

    private List<CapturedEvent> refusals() {
        return publisher.eventsByMethod("ResponseRejected");
    }

    private List<CapturedEvent> withdrawalsTo(final int target, final long rfqId) {
        return publisher.eventsByMethod("QuoteStatusUpdate").stream()
                .filter(e -> e.targetSessionId() == target && e.rfqId() == rfqId && e.status() == 6
                        && RfqProcessor.WITHDRAWN_BY_VENUE.equals(e.text()))
                .toList();
    }

    @Test
    @DisplayName("an acceptance over the requesters limit is refused nothing trades and another quote may be accepted")
    void anAcceptanceOverTheRequestersLimitIsRefusedNothingTradesAndAnotherQuoteMayBeAccepted() {
        engine = engine(false, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.REQUESTER_LIMIT);

        accept(1, REQUESTER, 11);

        assertThat(fills()).isEmpty();
        assertThat(refusals()).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(REQUESTER);
            assertThat(e.text()).isEqualTo("Position limit exceeded");
        });
        assertThat(risk.executing).isEmpty();

        accept(1, REQUESTER, 12);
        assertThat(fills()).hasSize(2);
    }

    @Test
    @DisplayName("the dealers limit under keep quote refuses with the dealers text and leaves the quote live")
    void theDealersLimitUnderKeepQuoteRefusesWithTheDealersTextAndLeavesTheQuoteLive() {
        engine = engine(false, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.DEALER_LIMIT);

        accept(1, REQUESTER, 11);

        assertThat(fills()).isEmpty();
        assertThat(refusals()).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqRiskCheck.DEALER_LIMIT_TEXT));
        assertThat(withdrawalsTo(DEALER_A, 1)).isEmpty();
        // The dealer is not told of the refusal.
        assertThat(publisher.events()).noneMatch(e -> e.targetSessionId() == DEALER_A
                && e.text() != null && e.text().contains("risk"));

        risk.verdictByDealer.remove(DEALER_A);
        accept(1, REQUESTER, 11);
        assertThat(fills()).hasSize(2);
    }

    @Test
    @DisplayName("the dealers limit under withdraw quote withdraws the quote")
    void theDealersLimitUnderWithdrawQuoteWithdrawsTheQuote() {
        engine = engine(false, true);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.DEALER_LIMIT);

        accept(1, REQUESTER, 11);

        assertThat(withdrawalsTo(DEALER_A, 1)).hasSize(1);
        risk.verdictByDealer.remove(DEALER_A);
        accept(1, REQUESTER, 11);
        assertThat(fills()).isEmpty();
        assertThat(refusals()).last().satisfies(e -> assertThat(e.text()).startsWith("Quote no longer active"));
    }

    @Test
    @DisplayName("a dealer that cannot trade is refused and its quotes on every open rfq are withdrawn")
    void aDealerThatCannotTradeIsRefusedAndItsQuotesOnEveryOpenRfqAreWithdrawn() {
        engine = engine(false, false);
        open(1, REQUESTER);
        open(2, OTHER_REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        quote(2, DEALER_A, 21, OFFER_A);
        quote(2, DEALER_B, 22, OFFER_B);
        risk.blockedDealers.add(DEALER_A);

        accept(1, REQUESTER, 11);

        assertThat(fills()).isEmpty();
        assertThat(refusals()).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqRiskCheck.DEALER_BLOCKED_TEXT));
        assertThat(withdrawalsTo(DEALER_A, 1)).hasSize(1);
        assertThat(withdrawalsTo(DEALER_A, 2)).hasSize(1);
        // The other RFQ goes on with its other quote.
        accept(2, OTHER_REQUESTER, 22);
        assertThat(fills()).hasSize(2);
    }

    @Test
    @DisplayName("a blocked dealers only quote withdrawn ends the rfq after the refusal")
    void aBlockedDealersOnlyQuoteWithdrawnEndsTheRfqAfterTheRefusal() {
        engine = engine(false, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        engine.onCommand(passOf(1, DEALER_B));
        closeQuoting();
        risk.blockedDealers.add(DEALER_A);

        accept(1, REQUESTER, 11);

        int refused = publisher.events().indexOf(refusals().getFirst());
        CapturedEvent ended = publisher.eventsByMethod("RfqEnded").getLast();
        assertThat(publisher.events().indexOf(ended)).isGreaterThan(refused);
    }

    @Test
    @DisplayName("a trade is counted in flight with both sides accounts before its first event")
    void aTradeIsCountedInFlightWithBothSidesAccountsBeforeItsFirstEvent() {
        engine = engine(false, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);

        accept(1, REQUESTER, 11);

        assertThat(fills()).hasSize(2);
        // Recorded before the trade's first event, so the poller can never settle it first.
        assertThat(risk.fillsPublishedBefore).containsExactly(0);
        assertThat(risk.executing).singleElement().satisfies(t -> {
            assertThat(t[0]).isNotZero();
            assertThat(t[1]).isEqualTo(INSTRUMENT);
            assertThat(t[3]).isEqualTo(0L);
            assertThat(t[4]).isEqualTo(ACCOUNT_A);
            assertThat(t[5]).isEqualTo(OFFER_A);
            assertThat(t[6]).isEqualTo(QTY);
        });
    }

    @Test
    @DisplayName("auto best passes over the best quote when its dealer cannot trade and trades the next")
    void autoBestPassesOverTheBestQuoteWhenItsDealerCannotTradeAndTradesTheNext() {
        engine = engine(true, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        risk.blockedDealers.add(DEALER_A);

        closeQuoting();

        assertThat(fills()).extracting(CapturedEvent::targetSessionId).containsExactlyInAnyOrder(REQUESTER, DEALER_B);
        assertThat(fills()).allSatisfy(e -> assertThat(e.price()).isEqualTo(OFFER_B));
        assertThat(withdrawalsTo(DEALER_A, 1)).hasSize(1);
    }

    @Test
    @DisplayName("auto best under withdraw quote withdraws a quote over the dealers limit and trades the next")
    void autoBestUnderWithdrawQuoteWithdrawsAQuoteOverTheDealersLimitAndTradesTheNext() {
        engine = engine(true, true);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.DEALER_LIMIT);

        closeQuoting();

        assertThat(withdrawalsTo(DEALER_A, 1)).hasSize(1);
        assertThat(fills()).extracting(CapturedEvent::targetSessionId).containsExactlyInAnyOrder(REQUESTER, DEALER_B);
        assertThat(fills()).allSatisfy(e -> assertThat(e.price()).isEqualTo(OFFER_B));
    }

    @Test
    @DisplayName("auto best under keep quote leaves a quote over the dealers limit live and trades the next")
    void autoBestUnderKeepQuoteLeavesAQuoteOverTheDealersLimitLiveAndTradesTheNext() {
        engine = engine(true, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.DEALER_LIMIT);

        closeQuoting();

        assertThat(withdrawalsTo(DEALER_A, 1)).isEmpty();
        assertThat(fills()).allSatisfy(e -> assertThat(e.price()).isEqualTo(OFFER_B));
    }

    @Test
    @DisplayName("auto best passes over the requesters limit on the best quote for the next")
    void autoBestPassesOverTheRequestersLimitOnTheBestQuoteForTheNext() {
        engine = engine(true, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.REQUESTER_LIMIT);

        closeQuoting();

        assertThat(fills()).allSatisfy(e -> assertThat(e.price()).isEqualTo(OFFER_B));
    }

    @Test
    @DisplayName("auto best with no quote passing ends the rfq telling the requester why and the dealers no reason")
    void autoBestWithNoQuotePassingEndsTheRfqTellingTheRequesterWhyAndTheDealersNoReason() {
        engine = engine(true, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.DEALER_LIMIT);
        risk.verdictByDealer.put(DEALER_B, RfqRiskCheck.REQUESTER_LIMIT);

        closeQuoting();

        assertThat(fills()).isEmpty();
        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(REQUESTER);
            assertThat(e.status()).isEqualTo(7);
            assertThat(e.text()).isEqualTo("No quote within the risk limits: Position limit exceeded");
        });
        assertThat(publisher.eventsByMethod("DealerNotice"))
                .extracting(CapturedEvent::targetSessionId).containsExactlyInAnyOrder(DEALER_A, DEALER_B);
        assertThat(publisher.eventsByMethod("DealerNotice"))
                .allSatisfy(e -> assertThat(e.text()).isEqualTo("No quote within the risk limits"));
    }

    @Test
    @DisplayName("auto best with only the dealers limits refusing tells the requester the dealers text")
    void autoBestWithOnlyTheDealersLimitsRefusingTellsTheRequesterTheDealersText() {
        engine = engine(true, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.DEALER_LIMIT);
        engine.onCommand(passOf(1, DEALER_B));

        closeQuoting();

        assertThat(publisher.eventsByMethod("RfqEnded")).last().satisfies(e -> assertThat(e.text())
                .isEqualTo("No quote within the risk limits: " + RfqRiskCheck.DEALER_LIMIT_TEXT));
    }

    @Test
    @DisplayName("auto best a requester that cannot trade stops the search and the block takes precedence")
    void autoBestARequesterThatCannotTradeStopsTheSearchAndTheBlockTakesPrecedence() {
        engine = engine(true, false);
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        quote(1, DEALER_B, 12, OFFER_B);
        risk.verdictByDealer.put(DEALER_A, RfqRiskCheck.REQUESTER_LIMIT);
        risk.verdictByDealer.put(DEALER_B, RfqRiskCheck.REQUESTER_BLOCKED);
        risk.requesterText = "Kill switch active";

        closeQuoting();

        assertThat(fills()).isEmpty();
        assertThat(publisher.eventsByMethod("RfqEnded")).last().satisfies(e -> assertThat(e.text())
                .isEqualTo("No quote within the risk limits: Kill switch active"));
    }

    @Test
    @DisplayName("a two-way request is checked on the side the requester takes and its firm from its request")
    void aTwoWayRequestIsCheckedOnTheSideTheRequesterTakesAndTheRequestersFirmFromItsRequest() {
        engine = engine(false, false);
        TestRfqCommand request = TestRfqCommand.quoteRequest(1, REQUESTER, INSTRUMENT, 2 /* two-way */, QTY);
        request.firmId = 9;
        engine.onCommand(request);
        quote(1, DEALER_A, 11, OFFER_A);

        // T-0312 (RQ-12): a hit naming no side is refused before any check; a buy is checked as a buy.
        accept(1, REQUESTER, 11);
        assertThat(fills()).isEmpty();
        assertThat(risk.checkedSides).isEmpty();
        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11, RfqCommand.RESPONSE_SIDE_BUY));

        assertThat(fills()).hasSize(2);
        assertThat(risk.checkedSides).containsExactly(0);
        assertThat(risk.checkedFirms).containsExactly(9);
        assertThat(risk.executing).singleElement().satisfies(t -> assertThat(t[3]).isEqualTo(0L));
    }

    @Test
    @DisplayName("a two-way hit refused for risk leaves no side behind and a hit the other way trades")
    void aTwoWayHitRefusedForRiskLeavesNoSideBehind() {
        engine = engine(false, false);
        engine.onCommand(TestRfqCommand.quoteRequest(1, REQUESTER, INSTRUMENT, 2 /* two-way */, QTY));
        quote(1, DEALER_A, 11, OFFER_A);
        risk.refuseSide = 0;

        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11, RfqCommand.RESPONSE_SIDE_BUY));
        assertThat(fills()).isEmpty();
        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11, RfqCommand.RESPONSE_SIDE_SELL));

        assertThat(risk.checkedSides).containsExactly(0, 1);
        assertThat(fills()).hasSize(2);
        assertThat(risk.executing).singleElement().satisfies(t -> assertThat(t[3]).isEqualTo(1L));
    }

    @Test
    @DisplayName("without a risk check every trade passes")
    void withoutARiskCheckEveryTradePasses() {
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(WINDOW_SECONDS, null, clock), new BestPriceStrategy(),
                new DealerRouter(Map.of(INSTRUMENT, new int[] {DEALER_A, DEALER_B}), new int[0]),
                RfqTradeReporter.none(), null, timerPublisher, new QuoteTypeEnforcer(false, 1), 4, true, false,
                0, 0, 0, 0, 120L, clock);
        engine = e;
        open(1, REQUESTER);
        quote(1, DEALER_A, 11, OFFER_A);
        accept(1, REQUESTER, 11);
        assertThat(fills()).hasSize(2);
    }

    private static TestRfqCommand passOf(final long rfqId, final int dealer) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 6;
        c.sessionId = dealer;
        c.rfqId = rfqId;
        return c;
    }
}
