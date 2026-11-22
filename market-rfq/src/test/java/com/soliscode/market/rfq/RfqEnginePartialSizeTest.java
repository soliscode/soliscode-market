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

import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.AlwaysHeldLeaseManager;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0358 (Feature 011 design "Partial sizes"): a dealer may quote less than the size asked, down to the
/// instrument's minimum, each side on its own size; the requester accepts at most the size quoted and at
/// least the minimum, and the trade is that size. Checked on the events the engine journals.
@Tag("unit")
class RfqEnginePartialSizeTest {

    private static final int REQUESTER = 1;
    private static final int D2 = 20;
    private static final int D3 = 30;
    private static final int SHOWN = 400;
    private static final int HIDDEN = 401;
    private static final int POOL = 4;
    private static final int WINDOW_SECONDS = 60;
    private static final long START = 1_800_000_000_000L;
    private static final long SIZE = 100L;
    private static final long MINIMUM = 40L;
    private static final int EXACT = 0;
    private static final int DEALER_QUANTITY = 1;
    private static final int MINIMUM_POLICY = 2;
    private static final int BUY = 0;
    private static final int SELL = 1;
    private static final int TWO_WAY = 2;
    private static final long HIT_REF = 66L;
    private static final long COUNTER_REF = 77L;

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
    private final List<Long> printedSizes = new ArrayList<>();
    private final SizePolicy policy = new SizePolicy();
    private RfqEngine engine = engine(DEALER_QUANTITY, false);

    private RfqEngine engine(final int quantityPolicy, final boolean autoBest) {
        return engine(quantityPolicy, autoBest, new BestPriceStrategy());
    }

    private RfqEngine engine(final int quantityPolicy, final boolean autoBest,
                             final QuoteSelectionStrategy strategy) {
        int[] every = {D2, D3};
        RfqTradeReporter reporter = new RfqTradeReporter((instrument, trade, price, qty, buy, nanos) -> {
            printedSizes.add(qty);
            return true;
        }, () -> true);
        RfqEngine e = new RfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(WINDOW_SECONDS, null, clock), strategy,
                new DealerRouter(Map.of(SHOWN, every, HIDDEN, every), every), reporter, null, timerPublisher,
                new QuoteTypeEnforcer(false, 1), POOL, true, true, quantityPolicy, autoBest ? 1 : 0, 0, 0, 120L,
                clock);
        e.setDealerPolicy(policy);
        return e;
    }

    // --- driving the engine ---

    private void request(final long rfqId, final int instrument, final int side) {
        engine.onCommand(TestRfqCommand.quoteRequest(rfqId, REQUESTER, instrument, side, SIZE));
    }

    /// A quote with each size as sent: OrderQty, BidSize, OfferSize (0 not sent).
    private void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer,
                       final long orderQty, final long bidSize, final long offerSize) {
        TestRfqCommand q = TestRfqCommand.quote(rfqId, dealer, quoteId, bid, offer, orderQty, 1);
        q.dealerId = dealer;
        q.bidQuantity = bidSize;
        q.askQuantity = offerSize;
        engine.onCommand(q);
    }

    private void offer(final long rfqId, final int dealer, final long quoteId, final long offerSize) {
        quote(rfqId, dealer, quoteId, 0L, 101L, 0L, 0L, offerSize);
    }

    private void hit(final long rfqId, final long quoteId, final int fixSide, final long orderQty) {
        TestRfqCommand h = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId, fixSide);
        h.requestRef = HIT_REF;
        h.quantity = orderQty;
        engine.onCommand(h);
    }

    private void lift(final long rfqId, final long quoteId, final long orderQty) {
        hit(rfqId, quoteId, RfqCommand.RESPONSE_SIDE_NONE, orderQty);
    }

    private void counter(final long rfqId, final long quoteId, final long offer, final long orderQty) {
        TestRfqCommand c = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId, RfqCommand.RESPONSE_SIDE_NONE);
        c.side = RfqCommand.RESPONSE_COUNTER;
        c.askPrice = offer;
        c.quantity = orderQty;
        c.requestRef = COUNTER_REF;
        engine.onCommand(c);
    }

    private void dealerAccepts(final long rfqId, final int dealer, final long quoteId) {
        TestRfqCommand a = new TestRfqCommand();
        a.commandType = 4;
        a.sessionId = dealer;
        a.rfqId = rfqId;
        a.quoteId = quoteId;
        a.side = RfqCommand.RESPONSE_DEALER_ACCEPTS;
        engine.onCommand(a);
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

    private RfqEvent lastStatusTo(final int dealer) {
        List<RfqEvent> updates = events(RfqEvent.QUOTE_STATUS, dealer);
        assertThat(updates).as("a status to " + dealer).isNotEmpty();
        return updates.get(updates.size() - 1);
    }

    private RfqEvent fillTo(final int session) {
        List<RfqEvent> fills = events(RfqEvent.TRADE_EXECUTED, session);
        assertThat(fills).as("one fill to " + session).hasSize(1);
        return fills.get(0);
    }

    private List<RfqBestExecutionView> records() {
        return journal.all().stream().filter(e -> e.eventType() == RfqEvent.BEST_EXECUTION)
                .map(RfqEvent::bestExecution).toList();
    }

    private void assertTraded(final long size) {
        assertThat(fillTo(REQUESTER).quantity()).as("the requester's fill").isEqualTo(size);
        assertThat(fillTo(D2).quantity()).as("the dealer's fill").isEqualTo(size);
        assertThat(printedSizes).as("the trade print").containsExactly(size);
    }

    // --- the quote ---

    @Test
    @DisplayName("a quote for less than the size asked, down to the minimum, is taken and shown at its size")
    void aQuoteForLessThanAskedDownToTheMinimumIsTakenAndShown() {
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, MINIMUM);

        assertThat(lastStatusTo(D2).status()).as("accepted").isZero();
        assertThat(events(RfqEvent.QUOTE_PRESENTED, REQUESTER)).singleElement().satisfies(p -> {
            assertThat(p.offerSize()).isEqualTo(MINIMUM);
            assertThat(p.bidSize()).isZero();
        });
    }

    @Test
    @DisplayName("a quote below the minimum is refused, naming the size field it stated")
    void aQuoteBelowTheMinimumIsRefusedNamingTheField() {
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, MINIMUM - 1);
        assertThat(lastStatusTo(D2).status()).isEqualTo(5);
        assertThat(lastStatusTo(D2).text()).isEqualTo("Quoted OfferSize 39 is below the minimum, 40");

        quote(1L, D3, 2L, 0L, 101L, 10L, 0L, 0L);
        assertThat(lastStatusTo(D3).text()).isEqualTo("Quoted OrderQty 10 is below the minimum, 40");
        assertThat(events(RfqEvent.QUOTE_PRESENTED, REQUESTER)).isEmpty();
    }

    @Test
    @DisplayName("a quote for the whole size asked is taken though below the minimum, with the size shown")
    void aQuoteForTheWholeSizeIsTakenThoughBelowTheMinimum() {
        policy.minimums.put(SHOWN, 150L);
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, SIZE);
        assertThat(lastStatusTo(D2).status()).isZero();
        lift(1L, 1L, 0L);
        assertTraded(SIZE);
    }

    @Test
    @DisplayName("with the size hidden a stated size below the minimum is refused; one stating none trades the request")
    void withTheSizeHiddenAQuoteStatingNoSizeTradesTheRequestedSize() {
        policy.minimums.put(HIDDEN, 150L);
        request(1L, HIDDEN, BUY);
        offer(1L, D2, 1L, SIZE);
        assertThat(lastStatusTo(D2).text()).as("the floor is the minimum alone: nothing tells the size")
                .isEqualTo("Quoted OfferSize 100 is below the minimum, 150");

        offer(1L, D3, 2L, 0L);
        assertThat(lastStatusTo(D3).status()).as("a quote stating no size is for the whole request").isZero();
        lift(1L, 2L, 0L);
        assertThat(fillTo(REQUESTER).quantity()).isEqualTo(SIZE);
    }

    @Test
    @DisplayName("a size sent at 0 or less is refused before the floor, on a side the requester may take only")
    void aSizeSentAtZeroOrLessIsRefused() {
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, -5L);
        assertThat(lastStatusTo(D2).text()).isEqualTo(QuoteSizes.NOT_ABOVE_ZERO);
        offer(1L, D3, 2L, -1L);                          // OfferSize 0 sent, as the session layer passes it
        assertThat(lastStatusTo(D3).text()).isEqualTo(QuoteSizes.NOT_ABOVE_ZERO);
        quote(1L, D3, 3L, 99L, 101L, -1L, 0L, 0L);       // OrderQty 0 sent
        assertThat(lastStatusTo(D3).text()).isEqualTo(QuoteSizes.NOT_ABOVE_ZERO);

        quote(1L, D2, 4L, 99L, 101L, 0L, -1L, 60L);      // BidSize 0 on a buy: not the requester's to take
        assertThat(lastStatusTo(D2).status()).isZero();
    }

    @Test
    @DisplayName("a side's own size wins over a disagreeing OrderQty")
    void aSidesOwnSizeWinsOverOrderQty() {
        request(1L, SHOWN, BUY);
        quote(1L, D2, 1L, 0L, 101L, SIZE, 0L, 60L);
        lift(1L, 1L, 0L);
        assertTraded(60L);
    }

    @Test
    @DisplayName("under EXACT each side the requester may take is checked on its own size")
    void underExactEachSideIsCheckedOnItsOwn() {
        engine = engine(EXACT, false);
        request(1L, SHOWN, TWO_WAY);
        quote(1L, D2, 1L, 99L, 101L, 0L, SIZE, 50L);
        assertThat(lastStatusTo(D2).text()).isEqualTo(QuoteSizes.NOT_REQUESTED);

        request(2L, SHOWN, BUY);
        quote(2L, D3, 2L, 99L, 101L, 0L, 50L, SIZE);
        assertThat(lastStatusTo(D3).status()).as("a one-way buy's bid size is not its to take").isZero();
    }

    @Test
    @DisplayName("a two-way quote of unequal sides is shown, and traded, at each side's size")
    void aTwoWayQuoteOfUnequalSidesIsShownAndTradedAtEachSidesSize() {
        request(1L, SHOWN, TWO_WAY);
        quote(1L, D2, 1L, 99L, 101L, 0L, SIZE, 50L);
        assertThat(events(RfqEvent.QUOTE_PRESENTED, REQUESTER)).singleElement().satisfies(p -> {
            assertThat(p.bidSize()).isEqualTo(SIZE);
            assertThat(p.offerSize()).isEqualTo(50L);
        });
        hit(1L, 1L, RfqCommand.RESPONSE_SIDE_BUY, 0L);
        assertTraded(50L);
    }

    @Test
    @DisplayName("a two-way quote with one side below the minimum is refused whole")
    void aTwoWayQuoteWithOneSideBelowTheMinimumIsRefused() {
        request(1L, SHOWN, TWO_WAY);
        quote(1L, D2, 1L, 99L, 101L, 0L, SIZE, MINIMUM - 10);
        assertThat(lastStatusTo(D2).text()).isEqualTo("Quoted OfferSize 30 is below the minimum, 40");
    }

    // --- the acceptance ---

    @Test
    @DisplayName("an acceptance for less than the quote trades that size, on both fills, the print and the record")
    void anAcceptanceForLessTradesThatSize() {
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, 80L);
        lift(1L, 1L, 50L);

        assertTraded(50L);
        assertThat(records()).singleElement().satisfies(r -> assertThat(r.tradeQuantity()).isEqualTo(50L));
    }

    @Test
    @DisplayName("an acceptance for more than the quote is refused, and the quote stays live")
    void anAcceptanceForMoreIsRefusedAndTheQuoteStaysLive() {
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, 80L);
        lift(1L, 1L, 90L);

        assertThat(events(RfqEvent.RESPONSE_REJECTED, REQUESTER)).singleElement().satisfies(r -> {
            assertThat(r.text()).isEqualTo("OrderQty (38) is above the quote's size, 80");
            assertThat(r.requestRef()).isEqualTo(HIT_REF);
        });
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).isEmpty();

        lift(1L, 1L, 80L);
        assertTraded(80L);
    }

    @Test
    @DisplayName("an acceptance below the minimum is refused")
    void anAcceptanceBelowTheMinimumIsRefused() {
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, 80L);
        lift(1L, 1L, MINIMUM - 1);
        assertThat(events(RfqEvent.RESPONSE_REJECTED, REQUESTER)).singleElement()
                .satisfies(r -> assertThat(r.text()).isEqualTo("OrderQty (38) is below the minimum, 40"));
    }

    @Test
    @DisplayName("an acceptance without OrderQty trades the quote's tradeable size, capped under MINIMUM")
    void anAcceptanceWithoutOrderQtyTradesTheTradeableSize() {
        engine = engine(MINIMUM_POLICY, false);
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, 150L);
        lift(1L, 1L, 0L);
        assertTraded(SIZE);
    }

    @Test
    @DisplayName("under EXACT the requester may take less than the whole size")
    void underExactTheRequesterMayTakeLess() {
        engine = engine(EXACT, false);
        request(1L, SHOWN, SELL);
        quote(1L, D2, 1L, 99L, 0L, SIZE, 0L, 0L);
        hit(1L, 1L, RfqCommand.RESPONSE_SIDE_NONE, 60L);
        assertTraded(60L);
    }

    // --- the counter ---

    @Test
    @DisplayName("a counter for part of the quote is passed on with its size, even hidden, and trades it")
    void aCounterForPartIsTradedAtItsSize() {
        request(1L, HIDDEN, BUY);
        offer(1L, D2, 1L, 80L);
        closeQuoting(1L);
        counter(1L, 1L, 100L, 50L);

        assertThat(events(RfqEvent.DEALER_NOTICE, D2)).singleElement()
                .satisfies(c -> assertThat(c.quantity()).as("the size the dealer is asked to trade").isEqualTo(50L));
        dealerAccepts(1L, D2, 1L);
        assertTraded(50L);
        assertThat(fillTo(REQUESTER).price()).isEqualTo(100L);
    }

    @Test
    @DisplayName("a counter for the whole quote carries no size when the RFQ hides it")
    void aCounterForTheWholeQuoteCarriesNoSizeHidden() {
        request(1L, HIDDEN, BUY);
        offer(1L, D2, 1L, 80L);
        closeQuoting(1L);
        counter(1L, 1L, 100L, 0L);
        assertThat(events(RfqEvent.DEALER_NOTICE, D2)).singleElement()
                .satisfies(c -> assertThat(c.quantity()).isZero());
        dealerAccepts(1L, D2, 1L);
        assertTraded(80L);
    }

    @Test
    @DisplayName("a counter for more than the quote is refused")
    void aCounterForMoreIsRefused() {
        request(1L, SHOWN, BUY);
        offer(1L, D2, 1L, 80L);
        closeQuoting(1L);
        counter(1L, 1L, 100L, 90L);
        assertThat(events(RfqEvent.DEALER_NOTICE, D2)).isEmpty();
        assertThat(events(RfqEvent.QUOTE_STATUS, REQUESTER)).anySatisfy(s -> {
            assertThat(s.status()).isEqualTo(RfqEventPublisher.QS_REJECTED);
            assertThat(s.text()).isEqualTo("OrderQty (38) is above the quote's size, 80");
        });
    }

    // --- resolution and the rest ---

    @Test
    @DisplayName("an RFQ keeps the minimum it opened under")
    void anRfqKeepsTheMinimumItOpenedUnder() {
        request(1L, SHOWN, BUY);
        policy.minimums.put(SHOWN, 90L);
        offer(1L, D2, 1L, 50L);
        assertThat(lastStatusTo(D2).status()).isZero();

        request(2L, SHOWN, BUY);
        offer(2L, D3, 2L, 50L);
        assertThat(lastStatusTo(D3).text()).isEqualTo("Quoted OfferSize 50 is below the minimum, 90");
    }

    @Test
    @DisplayName("a list's lines keep their own instruments' minimums")
    void aListsLinesKeepTheirOwnMinimums() {
        policy.minimums.put(HIDDEN, 10L);
        engine.onCommand(TestRfqCommand.quoteList(10L, REQUESTER).line(11L, SHOWN, BUY, SIZE)
                .line(12L, HIDDEN, BUY, SIZE));
        offer(11L, D2, 1L, 20L);
        offer(12L, D2, 2L, 20L);
        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).extracting(RfqEvent::quoteId, RfqEvent::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1L, 5),
                        org.assertj.core.groups.Tuple.tuple(2L, 0));
    }

    @Test
    @DisplayName("AUTO_BEST takes no quote below the minimum and trades the best one's size")
    void autoBestTakesNoQuoteBelowTheMinimum() {
        engine = engine(DEALER_QUANTITY, true);
        request(1L, SHOWN, BUY);
        quote(1L, D2, 1L, 0L, 100L, 0L, 0L, 30L);
        quote(1L, D3, 2L, 0L, 101L, 0L, 0L, 70L);
        closeQuoting(1L);
        assertThat(fillTo(REQUESTER).quantity()).isEqualTo(70L);
        assertThat(fillTo(D3).quantity()).isEqualTo(70L);
    }

    @Test
    @DisplayName("the status answer about a quote its dealer's disconnect ended gives each side's size")
    void aRememberedQuotesStatusAnswerGivesEachSidesSize() {
        request(1L, SHOWN, TWO_WAY);
        quote(1L, D2, 1L, 99L, 101L, 0L, SIZE, 50L);
        TestRfqCommand down = new TestRfqCommand();
        down.commandType = 7;
        down.sessionId = 77;
        down.dealerId = D2;
        down.side = 1;
        down.participantId = 600;
        engine.onCommand(down);

        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = 78;
        status.dealerId = D2;
        status.participantId = 600;
        status.rfqId = 1L;
        engine.onCommand(status);
        assertThat(events(RfqEvent.STATUS_REPORT, D2)).anySatisfy(s -> {
            assertThat(s.quoteId()).isEqualTo(1L);
            assertThat(s.bidSize()).isEqualTo(SIZE);
            assertThat(s.offerSize()).isEqualTo(50L);
        });
        assertThat(journal.all().stream().filter(e -> e.eventType() == RfqEvent.ENDED_RECORD).toList())
                .singleElement().satisfies(r -> {
            assertThat(r.bidSize()).isEqualTo(SIZE);
            assertThat(r.offerSize()).isEqualTo(50L);
        });
    }

    private void dealerDown(final int dealer, final int participant) {
        TestRfqCommand down = new TestRfqCommand();
        down.commandType = 7;
        down.sessionId = 77;
        down.dealerId = dealer;
        down.side = 1;
        down.participantId = participant;
        engine.onCommand(down);
    }

    private List<RfqEvent> statusAnswersOf(final int dealer, final int participant, final long rfqId) {
        int before = journal.all().size();
        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = 78;
        status.dealerId = dealer;
        status.participantId = participant;
        status.rfqId = rfqId;
        engine.onCommand(status);
        return journal.all().subList(before, journal.all().size()).stream()
                .filter(e -> e.eventType() == RfqEvent.STATUS_REPORT && e.quoteId() != 0L).toList();
    }

    @Test
    @DisplayName("a remembered quote keeps each side's size across a restart, and an older entry its one size")
    void aRememberedQuotesSizesSurviveARestart() {
        request(1L, SHOWN, TWO_WAY);
        quote(1L, D2, 1L, 99L, 101L, 0L, SIZE, 50L);
        dealerDown(D2, 600);
        List<RfqEvent> firstRun = new ArrayList<>(journal.all());

        engine = engine(DEALER_QUANTITY, false);
        engine.recover(journal.readerAfter(0));
        engine.restart();
        assertThat(statusAnswersOf(D2, 600, 1L)).singleElement().satisfies(s -> {
            assertThat(s.bidSize()).isEqualTo(SIZE);
            assertThat(s.offerSize()).isEqualTo(50L);
        });

        // An entry journaled before T-0358: BidSize and OfferSize 0, its one size in the quantity.
        ListRfqEventJournal older = new ListRfqEventJournal();
        firstRun.forEach(e -> older.all().add(e.eventType() == RfqEvent.ENDED_RECORD ? new OneSize(e) : e));
        engine = engine(DEALER_QUANTITY, false);
        engine.recover(older.readerAfter(0));
        engine.restart();
        assertThat(statusAnswersOf(D2, 600, 1L)).singleElement().satisfies(s -> {
            assertThat(s.bidSize()).as("the one size at both sides").isEqualTo(SIZE);
            assertThat(s.offerSize()).isEqualTo(SIZE);
        });
    }

    @Test
    @DisplayName("the record's strategy rank of a two-way RFQ ranks by the size on the side traded")
    void theRecordsStrategyRankIsOnTheSizeOfTheSideTraded() {
        engine = engine(DEALER_QUANTITY, false, new BestPriceAndSizeStrategy());
        request(1L, SHOWN, TWO_WAY);
        quote(1L, D2, 1L, 99L, 101L, 0L, SIZE, 50L);
        quote(1L, D3, 2L, 99L, 101L, 0L, 60L, 60L);
        hit(1L, 2L, RfqCommand.RESPONSE_SIDE_BUY, 0L);

        assertThat(records()).singleElement().satisfies(r -> {
            int d3 = r.quoteId(0) == 2L ? 0 : 1;
            assertThat(r.strategyRank(d3)).as("bought: 60 offered beats 50").isEqualTo(1);
            assertThat(r.strategyRank(1 - d3)).isEqualTo(2);
        });
    }

    /// An `ENDED_RECORD` as one journaled before T-0358 reads back: no BidSize or OfferSize.
    private record OneSize(RfqEvent e) implements RfqEvent {
        @Override public int eventType() { return e.eventType(); }
        @Override public int targetSessionId() { return e.targetSessionId(); }
        @Override public int status() { return e.status(); }
        @Override public long rfqId() { return e.rfqId(); }
        @Override public long quoteId() { return e.quoteId(); }
        @Override public int instrumentId() { return e.instrumentId(); }
        @Override public int side() { return e.side(); }
        @Override public long price() { return e.price(); }
        @Override public long quantity() { return e.quantity(); }
        @Override public long offerPrice() { return e.offerPrice(); }
        @Override public String text() { return e.text(); }
        @Override public int participantId() { return e.participantId(); }
        @Override public int schemaVersion() { return e.schemaVersion(); }
    }

    /// Every dealer's own firm; a minimum per instrument, [#MINIMUM] by default.
    private static final class SizePolicy implements DealerPolicy {
        final Set<Integer> hidden = new HashSet<>(Set.of(HIDDEN));
        final Map<Integer, Long> minimums = new HashMap<>(Map.of(SHOWN, MINIMUM));

        @Override public int firmOf(final int dealerId) { return dealerId / 10; }
        @Override public boolean isDealerFirm(final int firmId) { return true; }
        @Override public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) { return true; }
        @Override public int minDealers(final int instrumentId) { return 1; }
        @Override public int maxDealers(final int instrumentId) { return Integer.MAX_VALUE; }
        @Override public boolean singleDealerWindow(final int instrumentId) { return false; }
        @Override public boolean showsSize(final int instrumentId) { return !hidden.contains(instrumentId); }
        @Override public long minQuoteSize(final int instrumentId) { return minimums.getOrDefault(instrumentId, 0L); }
    }
}
