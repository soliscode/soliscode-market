/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqSessionState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.AlwaysHeldLeaseManager;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0312 (RQ-12, Feature 011 design "Two-way requests and size disclosure"): a request without Side asks
/// for a two-way market and the requester chooses its side when it accepts; an instrument may hide the
/// request's size from dealers. Checked on the events the engine journals.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineTwoWayTest {

    private static final int REQUESTER = 1;
    private static final int D2 = 20;
    private static final int D3 = 30;
    private static final int SHOWN = 400;
    private static final int HIDDEN = 401;
    private static final int POOL = 4;
    private static final int WINDOW_SECONDS = 60;
    private static final long START = 1_800_000_000_000L;
    private static final long SIZE = 100L;
    private static final int EXACT = 0;
    private static final int DEALER_QUANTITY = 1;
    private static final long HIT_REF = 66L;

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final ListRfqEventJournal journal = new ListRfqEventJournal();
    private final RfqEventPublisher publisher = new RfqEventPublisher(journal, new AlwaysHeldLeaseManager());
    private final RfqProcessorPool pool = new RfqProcessorPool(POOL, 8, new QuoteTypeEnforcer(false, 1));
    private final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(new CapturingTransport());
    private final List<Boolean> prints = new ArrayList<>();
    private final SizePolicy policy = new SizePolicy();
    private final RfqEngineTestSupport.RecordingCommandLog log = new RfqEngineTestSupport.RecordingCommandLog();
    private TestRfqEngine engine = engine(EXACT, false);

    private TestRfqEngine engine(final int quantityPolicy, final boolean autoBest) {
        int[] every = {D2, D3};
        RfqTradeReporter reporter = new RfqTradeReporter((instrument, trade, price, qty, buy, nanos) -> {
            prints.add(buy);
            return true;
        }, () -> true);
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(WINDOW_SECONDS, null, clock), new BestPriceStrategy(),
                new DealerRouter(Map.of(SHOWN, every, HIDDEN, every), every), reporter, null, timerPublisher,
                new QuoteTypeEnforcer(false, 1), POOL, true, true, quantityPolicy, autoBest ? 1 : 0, 0, 0, 120L,
                clock);
        e.setDealerPolicy(policy);
        e.setCommandLog(log);
        return e;
    }

    // --- driving the engine ---

    private void request(final long rfqId, final int instrument, final int side) {
        engine.onCommand(TestRfqCommand.quoteRequest(rfqId, REQUESTER, instrument, side, SIZE));
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer,
                       final long size) {
        TestRfqCommand q = TestRfqCommand.quote(rfqId, dealer, quoteId, bid, offer, size, 1);
        q.dealerId = dealer;
        engine.onCommand(q);
    }

    private void hit(final long rfqId, final long quoteId, final int fixSide) {
        TestRfqCommand h = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId, fixSide);
        h.requestRef = HIT_REF;
        engine.onCommand(h);
    }

    private void counter(final long rfqId, final long quoteId, final long bid, final long offer, final int fixSide) {
        TestRfqCommand c = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId, fixSide);
        c.side = RfqCommand.RESPONSE_COUNTER;
        c.bidPrice = bid;
        c.askPrice = offer;
        engine.onCommand(c);
    }

    private void statusRequestOf(final int dealer, final long rfqId) {
        TestRfqCommand s = new TestRfqCommand();
        s.commandType = 10;
        s.sessionId = dealer;
        s.dealerId = dealer;
        s.rfqId = rfqId;
        engine.onCommand(s);
    }

    private void closeQuoting(final long rfqId) {
        TestRfqCommand t = new TestRfqCommand();
        t.commandType = 5;
        t.rfqId = rfqId;
        t.timerType = 1;
        engine.onCommand(t);
    }

    // --- reading what was told ---

    private List<RfqEvent> events(final int type, final int target) {
        return journal.all().stream().filter(e -> e.eventType() == type && e.targetSessionId() == target).toList();
    }

    private RfqEvent fillTo(final int session) {
        List<RfqEvent> fills = events(RfqEvent.TRADE_EXECUTED, session);
        assertThat(fills).as("one fill to " + session).hasSize(1);
        return fills.get(0);
    }

    private RfqEvent lastStatusTo(final int dealer) {
        List<RfqEvent> updates = events(RfqEvent.QUOTE_STATUS, dealer);
        assertThat(updates).as("a status to " + dealer).isNotEmpty();
        return updates.get(updates.size() - 1);
    }

    // --- two-way requests ---

    @Test
    @DisplayName("a two-way request asks for both prices and the requester buys at the offer")
    void aTwoWayRequestAsksForBothPricesAndTheRequesterBuysAtTheOffer() {
        request(1L, SHOWN, 2);
        assertThat(events(RfqEvent.INVITATION, D2)).singleElement()
                .satisfies(i -> assertThat(i.side()).as("two-way: no side for the dealer").isEqualTo(2));
        quote(1L, D2, 1L, 0L, 101L, 0L);
        assertThat(lastStatusTo(D2).status()).as("one price only is refused").isEqualTo(5);
        assertThat(lastStatusTo(D2).text()).isEqualTo("Both BidPx and OfferPx are required");
        quote(1L, D2, 2L, 99L, 101L, 0L);
        quote(1L, D3, 3L, 98L, 100L, 0L);

        hit(1L, 3L, RfqCommand.RESPONSE_SIDE_BUY);

        RfqEvent requester = fillTo(REQUESTER);
        assertThat(requester.side()).as("the requester bought").isZero();
        assertThat(requester.price()).as("at the offer").isEqualTo(100L);
        assertThat(requester.quantity()).isEqualTo(SIZE);
        assertThat(fillTo(D3).side()).as("the dealer sold").isEqualTo(1);
        assertThat(prints).as("the trade print's aggressor").containsExactly(true);
    }

    @Test
    @DisplayName("a two-way request sold trades at the bid")
    void aTwoWayRequestSoldTradesAtTheBid() {
        request(1L, SHOWN, 2);
        quote(1L, D2, 2L, 99L, 101L, 0L);
        quote(1L, D3, 3L, 98L, 100L, 0L);

        hit(1L, 2L, RfqCommand.RESPONSE_SIDE_SELL);

        assertThat(fillTo(REQUESTER).side()).isEqualTo(1);
        assertThat(fillTo(REQUESTER).price()).isEqualTo(99L);
        assertThat(fillTo(D2).side()).isZero();
        assertThat(prints).containsExactly(false);
    }

    @Test
    @DisplayName("a two-way hit naming no side is refused, the RFQ stays open, and a hit naming a side trades")
    void aTwoWayHitNamingNoSideIsRefused() {
        request(1L, SHOWN, 2);
        quote(1L, D2, 2L, 99L, 101L, 0L);

        hit(1L, 2L, RfqCommand.RESPONSE_SIDE_NONE);

        assertThat(events(RfqEvent.RESPONSE_REJECTED, REQUESTER)).singleElement().satisfies(r -> {
            assertThat(r.text()).isEqualTo(RfqProcessor.SIDE_REQUIRED);
            assertThat(r.requestRef()).isEqualTo(HIT_REF);
        });
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).isEmpty();
        hit(1L, 2L, RfqCommand.RESPONSE_SIDE_BUY);
        assertThat(fillTo(REQUESTER).price()).isEqualTo(101L);
    }

    @Test
    @DisplayName("a refused acceptance carries the side the hit named, on a live RFQ and on one that has ended")
    void aRefusedAcceptanceCarriesTheSideTheHitNamed() {
        request(1L, SHOWN, 2);
        quote(1L, D2, 2L, 99L, 101L, 0L);
        hit(1L, 9L, RfqCommand.RESPONSE_SIDE_BUY);          // no such quote
        hit(1L, 2L, RfqCommand.RESPONSE_SIDE_SELL);         // trades: the RFQ ends
        hit(1L, 2L, RfqCommand.RESPONSE_SIDE_BUY);          // on an ended RFQ

        assertThat(events(RfqEvent.RESPONSE_REJECTED, REQUESTER)).extracting(RfqEvent::side)
                .as("buy, then buy again on the ended RFQ").containsExactly(0, 0);
    }

    @Test
    @DisplayName("a two-way counter accepted trades the side it named, and a re-quote answering it needs both prices")
    void aTwoWayCounterAcceptedTradesTheSideItNamed() {
        request(1L, SHOWN, 2);
        quote(1L, D2, 2L, 99L, 101L, 0L);
        closeQuoting(1L);
        counter(1L, 2L, 0L, 100L, RfqCommand.RESPONSE_SIDE_BUY);

        // The dealer's re-quote, answering a buy counter, still quotes both sides: a one-sided one is refused.
        quote(1L, D2, 3L, 0L, 100L, 0L);
        assertThat(lastStatusTo(D2).text()).isEqualTo("Both BidPx and OfferPx are required");
        assertThat(engine.processorOf(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);

        TestRfqCommand accept = new TestRfqCommand();
        accept.commandType = 4;
        accept.sessionId = D2;
        accept.rfqId = 1L;
        accept.quoteId = 2L;
        accept.side = RfqCommand.RESPONSE_DEALER_ACCEPTS;
        engine.onCommand(accept);

        assertThat(fillTo(REQUESTER).side()).isZero();
        assertThat(fillTo(REQUESTER).price()).isEqualTo(100L);
        assertThat(fillTo(D2).side()).isEqualTo(1);
    }

    @Test
    @DisplayName("a dealer's status answer about its countered quote gives the counter's side with its price")
    void aDealersStatusAnswerAboutItsCounteredQuoteGivesTheCountersSide() {
        request(1L, SHOWN, 2);
        quote(1L, D2, 2L, 99L, 101L, 0L);
        closeQuoting(1L);
        counter(1L, 2L, 98L, 0L, RfqCommand.RESPONSE_SIDE_SELL);

        statusRequestOf(D2, 1L);

        assertThat(events(RfqEvent.STATUS_REPORT, D2)).filteredOn(e -> e.quoteId() == 2L).singleElement()
                .satisfies(e -> {
                    assertThat(e.counterPrice()).isEqualTo(98L);
                    assertThat(e.side()).as("sell").isEqualTo(1);
                });
    }

    @Test
    @DisplayName("under AUTO_BEST a two-way request is refused, alone and as a line of a list")
    void underAutoBestATwoWayRequestIsRefused() {
        engine = engine(EXACT, true);
        request(1L, SHOWN, 2);

        assertThat(events(RfqEvent.REQUEST_REJECTED, REQUESTER)).singleElement().satisfies(r -> {
            assertThat(r.status()).isEqualTo(RfqEventPublisher.REJECT_OTHER);
            assertThat(r.text()).isEqualTo(RfqProcessor.TWO_WAY_AUTO_BEST_REFUSED);
        });
        assertThat(events(RfqEvent.INVITATION, D2)).isEmpty();

        engine.onCommand(TestRfqCommand.quoteList(10L, REQUESTER).line(11L, SHOWN, 0, SIZE).line(12L, SHOWN, 2, SIZE));
        assertThat(events(RfqEvent.REQUEST_REJECTED, REQUESTER)).extracting(RfqEvent::rfqId).contains(12L)
                .doesNotContain(11L);
        assertThat(engine.processorOf(11L)).as("the one-way line opens").isNotNull();
    }

    // --- size disclosure ---

    @Test
    @DisplayName("an instrument hiding the size flags its invitations hidden with the true size")
    void anInstrumentHidingTheSizeFlagsItsInvitations() {
        request(1L, HIDDEN, 0);
        request(2L, SHOWN, 0);

        assertThat(events(RfqEvent.INVITATION, D2)).extracting(RfqEvent::rfqId, RfqEvent::status, RfqEvent::quantity)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(1L, RfqEvent.INVITATION_SIZE_HIDDEN, SIZE),
                        org.assertj.core.groups.Tuple.tuple(2L, 0, SIZE));
    }

    @Test
    @DisplayName("a whole-list invitation flags only the lines that hide the size")
    void aWholeListInvitationFlagsOnlyTheLinesThatHideTheSize() {
        engine.setListSettings(new RfqListSettings(false, true, 0, -1));
        engine.onCommand(TestRfqCommand.quoteList(10L, REQUESTER).line(11L, HIDDEN, 0, SIZE).line(12L, SHOWN, 1, SIZE));

        assertThat(events(RfqEvent.INVITATION, D2)).extracting(RfqEvent::rfqId, RfqEvent::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(11L, RfqEvent.INVITATION_SIZE_HIDDEN),
                        org.assertj.core.groups.Tuple.tuple(12L, 0));
    }

    @Test
    @DisplayName("an RFQ keeps the size disclosure it opened under")
    void anRfqKeepsTheSizeDisclosureItOpenedUnder() {
        request(1L, SHOWN, 0);
        policy.hidden.add(SHOWN);
        quote(1L, D2, 2L, 0L, 101L, SIZE);

        assertThat(lastStatusTo(D2).status()).as("a stated size is taken: the RFQ shows its size").isZero();
        request(2L, SHOWN, 0);
        assertThat(events(RfqEvent.INVITATION, D2)).filteredOn(i -> i.rfqId() == 2L).singleElement()
                .satisfies(i -> assertThat(i.status()).isEqualTo(RfqEvent.INVITATION_SIZE_HIDDEN));
    }

    @Test
    @DisplayName("with the size hidden under EXACT a dealer quotes without a size and any stated size is refused alike")
    void withTheSizeHiddenUnderExactAnyStatedSizeIsRefusedAlike() {
        request(1L, HIDDEN, 0);
        quote(1L, D2, 1L, 0L, 101L, SIZE);              // the right size
        RfqEvent right = lastStatusTo(D2);
        quote(1L, D2, 2L, 0L, 101L, 50L);               // a wrong one
        RfqEvent wrong = lastStatusTo(D2);

        assertThat(right.status()).isEqualTo(5);
        assertThat(right.text()).isEqualTo(RfqProcessor.SIZE_NOT_SHOWN);
        assertThat(wrong.text()).as("the same refusal: no size can be found by trying").isEqualTo(right.text());

        quote(1L, D2, 3L, 0L, 101L, 0L);
        assertThat(lastStatusTo(D2).status()).as("without a size").isZero();
        hit(1L, 3L, RfqCommand.RESPONSE_SIDE_NONE);
        assertThat(fillTo(REQUESTER).quantity()).as("for the requested size").isEqualTo(SIZE);
        assertThat(fillTo(D2).quantity()).isEqualTo(SIZE);
    }

    @Test
    @DisplayName("with the size hidden under DEALER_QUANTITY a dealer states its size, or quotes for the requested one")
    void withTheSizeHiddenUnderDealerQuantityADealerStatesItsSize() {
        engine = engine(DEALER_QUANTITY, false);
        request(1L, HIDDEN, 0);
        quote(1L, D2, 1L, 0L, 101L, 40L);
        quote(1L, D3, 2L, 0L, 102L, 0L);
        assertThat(lastStatusTo(D2).status()).isZero();
        assertThat(lastStatusTo(D3).status()).isZero();

        hit(1L, 1L, RfqCommand.RESPONSE_SIDE_NONE);
        assertThat(fillTo(REQUESTER).quantity()).isEqualTo(40L);
    }

    @Test
    @DisplayName("status answers and the quote shown restate the sizes the dealer stated, none when it stated none")
    void statusAnswersAndTheQuoteShownRestateTheStatedSizes() {
        engine = engine(DEALER_QUANTITY, false);
        request(1L, HIDDEN, 0);
        quote(1L, D2, 1L, 0L, 101L, 0L);
        quote(1L, D3, 2L, 0L, 102L, 40L);

        statusRequestOf(D2, 1L);
        statusRequestOf(D3, 1L);

        assertThat(events(RfqEvent.STATUS_REPORT, D2)).filteredOn(e -> e.quoteId() == 1L).singleElement()
                .satisfies(e -> assertThat(e.offerSize()).as("not the hidden size").isZero());
        assertThat(events(RfqEvent.STATUS_REPORT, D3)).filteredOn(e -> e.quoteId() == 2L).singleElement()
                .satisfies(e -> assertThat(e.offerSize()).isEqualTo(40L));
        assertThat(events(RfqEvent.QUOTE_PRESENTED, REQUESTER)).extracting(RfqEvent::quoteId, RfqEvent::offerSize)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1L, 0L),
                        org.assertj.core.groups.Tuple.tuple(2L, 40L));
    }

    @Test
    @DisplayName("a counter passed on with the size hidden carries no size")
    void aCounterPassedOnWithTheSizeHiddenCarriesNoSize() {
        request(1L, HIDDEN, 0);
        quote(1L, D2, 1L, 0L, 101L, 0L);
        closeQuoting(1L);
        counter(1L, 1L, 0L, 100L, RfqCommand.RESPONSE_SIDE_NONE);

        assertThat(events(RfqEvent.DEALER_NOTICE, D2)).filteredOn(e -> e.status() == RfqEventPublisher.RESP_COUNTER)
                .singleElement().satisfies(c -> {
                    assertThat(c.price()).isEqualTo(100L);
                    assertThat(c.quantity()).isZero();
                });
    }

    @Test
    @DisplayName("a restart's record of an RFQ hiding its size has the requested size and the record the side")
    void aRestartsRecordOfAnRfqHidingItsSizeHasTheRequestedSize() {
        request(1L, HIDDEN, 2);
        quote(1L, D2, 1L, 99L, 101L, 0L);
        request(2L, SHOWN, 2);
        quote(2L, D2, 2L, 99L, 101L, 0L);
        hit(2L, 2L, RfqCommand.RESPONSE_SIDE_BUY);
        assertThat(records()).singleElement().satisfies(r -> {
            assertThat(r.side()).isEqualTo(2);
            assertThat(r.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_BUY);
        });

        TestRfqEngine restarted = engine(EXACT, false);
        restarted.continueFrom(engine);
        restarted.start(log, journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(com.soliscode.market.api.RfqRunSettings.RESTART_END));

        assertThat(records()).filteredOn(r -> r.rfqId() == 1L).singleElement().satisfies(r -> {
            assertThat(r.incomplete()).isFalse();
            assertThat(r.quantity()).as("the true size").isEqualTo(SIZE);
            assertThat(r.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_NONE);
        });
    }

    private List<RfqBestExecutionView> records() {
        return journal.all().stream().filter(e -> e.eventType() == RfqEvent.BEST_EXECUTION)
                .map(RfqEvent::bestExecution).toList();
    }

    /// Every dealer's own firm; the size hidden on [#HIDDEN] and on the instruments added to `hidden`.
    private static final class SizePolicy implements DealerPolicy {
        final Set<Integer> hidden = new HashSet<>(Set.of(HIDDEN));

        @Override public int firmOf(final int dealerId) { return dealerId / 10; }
        @Override public boolean isDealerFirm(final int firmId) { return true; }
        @Override public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) { return true; }
        @Override public int minDealers(final int instrumentId) { return 1; }
        @Override public int maxDealers(final int instrumentId) { return Integer.MAX_VALUE; }
        @Override public boolean singleDealerWindow(final int instrumentId) { return false; }
        @Override public boolean showsSize(final int instrumentId) { return !hidden.contains(instrumentId); }
    }
}
