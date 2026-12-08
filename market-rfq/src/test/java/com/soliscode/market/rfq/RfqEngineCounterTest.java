/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.api.RfqSessionState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.AlwaysHeldLeaseManager;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.MinDealerWindowStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0357 (Feature 011 design "Counters", Rule NEG, RQ-18): a requester counters a quote it was shown;
/// the countered dealer accepts (the trade at the counter's price), re-quotes or declines, or lets the
/// reply window pass. Checked on the events the engine journals: who is told what, with which prices,
/// sides and references, and how the RFQ's state and timers follow.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineCounterTest {

    private static final int REQUESTER = 1;
    private static final int D2 = 20;
    private static final int D3 = 30;
    private static final int D5 = 50;
    private static final int INSTRUMENT = 400;
    private static final int INSTRUMENT_2 = 401;
    private static final int POOL = 4;
    private static final int WINDOW_SECONDS = 60;
    private static final long START = 1_800_000_000_000L;
    private static final long SIZE = 100L;
    /// The session layer's reference of the requester's counter, and of the dealer's accept.
    private static final long COUNTER_REF = 77L;
    private static final long ACCEPT_REF = 88L;
    private static final int TIMER_WINDOW = 1;
    private static final int TIMER_SELECTION = 3;
    private static final int TIMER_NEGOTIATION = 4;

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final ListRfqEventJournal journal = new ListRfqEventJournal();
    private final RfqEventPublisher publisher = new RfqEventPublisher(journal, new AlwaysHeldLeaseManager());
    private final RfqProcessorPool pool = new RfqProcessorPool(POOL, 8, new QuoteTypeEnforcer(false, 1));
    private final CapturingTransport timers = new CapturingTransport();
    private final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
    private TestRfqEngine engine = engine(true, 0, 0);

    private TestRfqEngine engine(final boolean allowNegotiation, final int selectionSeconds, final int replySeconds) {
        return engine(allowNegotiation, selectionSeconds, replySeconds,
                new TimerWindowStrategy(WINDOW_SECONDS, null, clock));
    }

    private TestRfqEngine engine(final boolean allowNegotiation, final int selectionSeconds, final int replySeconds,
                             final QuoteWindowStrategy window) {
        int[] every = {D2, D3, D5};
        return new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, window, new BestPriceStrategy(),
                new DealerRouter(Map.of(INSTRUMENT, every, INSTRUMENT_2, every), every), RfqTradeReporter.none(),
                null, timerPublisher,
                new QuoteTypeEnforcer(false, 1), POOL, false, allowNegotiation, 0, 0, selectionSeconds, replySeconds,
                120L, clock);
    }

    // --- driving the engine ---

    private void request(final long rfqId, final int side) {
        engine.onCommand(TestRfqCommand.quoteRequest(rfqId, REQUESTER, INSTRUMENT, side, SIZE));
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer) {
        quote(rfqId, dealer, quoteId, bid, offer, 1);
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer,
                       final int quoteType) {
        TestRfqCommand q = TestRfqCommand.quote(rfqId, dealer, quoteId, bid, offer, SIZE, quoteType);
        q.dealerId = dealer;
        engine.onCommand(q);
    }

    /// The quote window's timer fires: quoting closes.
    private void closeQuoting(final long rfqId) {
        engine.onCommand(timer(rfqId, 0L, TIMER_WINDOW));
    }

    private static TestRfqCommand timer(final long rfqId, final long quoteId, final int type) {
        TestRfqCommand t = new TestRfqCommand();
        t.commandType = 5;
        t.rfqId = rfqId;
        t.quoteId = quoteId;
        t.timerType = type;
        return t;
    }

    /// The requester counters `quoteId`: its price in the field the session layer puts it in.
    private void counter(final long rfqId, final long quoteId, final long bid, final long offer) {
        counter(rfqId, quoteId, bid, offer, 0L);
    }

    private void counter(final long rfqId, final long quoteId, final long bid, final long offer, final long size) {
        counter(rfqId, quoteId, bid, offer, size, 0);
    }

    /// T-0312: a counter naming `fixSide` (1 buy, 2 sell, 0 none), as it must on a two-way request.
    private void counter(final long rfqId, final long quoteId, final long bid, final long offer, final long size,
                         final int fixSide) {
        TestRfqCommand c = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId);
        c.responseSide = fixSide;
        c.side = RfqCommand.RESPONSE_COUNTER;
        c.bidPrice = bid;
        c.askPrice = offer;
        c.quantity = size;
        c.requestRef = COUNTER_REF;
        engine.onCommand(c);
    }

    private void dealerAnswer(final long rfqId, final int dealer, final long quoteId, final int code,
                              final long price) {
        TestRfqCommand a = new TestRfqCommand();
        a.commandType = 4;
        a.sessionId = dealer;
        a.rfqId = rfqId;
        a.quoteId = quoteId;
        a.side = code;
        a.bidPrice = price;
        a.requestRef = code == RfqCommand.RESPONSE_DEALER_ACCEPTS ? ACCEPT_REF : 0L;
        engine.onCommand(a);
    }

    private void accept(final long rfqId, final int dealer, final long quoteId) {
        dealerAnswer(rfqId, dealer, quoteId, RfqCommand.RESPONSE_DEALER_ACCEPTS, 0L);
    }

    private void decline(final long rfqId, final int dealer, final long quoteId) {
        dealerAnswer(rfqId, dealer, quoteId, RfqCommand.RESPONSE_DEALER_DECLINES, 0L);
    }

    private void hit(final long rfqId, final long quoteId) {
        engine.onCommand(TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId));
    }

    /// The timers due by `atMs`, fired and applied.
    private List<RfqCommand> fireTimersAt(final long atMs) {
        now.set(atMs);
        int before = timers.sent().size();
        timerPublisher.fireExpired(atMs);
        List<RfqCommand> fired = new ArrayList<>(timers.sent().subList(before, timers.sent().size()));
        fired.forEach(engine::onCommand);
        return fired;
    }

    // --- reading what was told ---

    private List<RfqEvent> events(final int type, final int target) {
        return journal.all().stream().filter(e -> e.eventType() == type && e.targetSessionId() == target).toList();
    }

    private List<RfqEvent> to(final int target) {
        return journal.all().stream().filter(e -> e.targetSessionId() == target).toList();
    }

    private RfqEvent onlyCounterTo(final int dealer) {
        List<RfqEvent> counters = events(RfqEvent.DEALER_NOTICE, dealer).stream()
                .filter(e -> e.status() == RfqEventPublisher.RESP_COUNTER).toList();
        assertThat(counters).as("one counter to " + dealer).hasSize(1);
        return counters.get(0);
    }

    /// The QuoteStatusReports to the requester about its counter: those with its counter's reference.
    private List<RfqEvent> counterReportsToRequester() {
        return events(RfqEvent.QUOTE_STATUS, REQUESTER).stream().filter(e -> e.requestRef() == COUNTER_REF).toList();
    }

    private RfqEvent lastCounterReport() {
        List<RfqEvent> reports = counterReportsToRequester();
        assertThat(reports).as("a report about the counter").isNotEmpty();
        return reports.get(reports.size() - 1);
    }

    private RfqProcessor processor(final long rfqId) {
        RfqProcessor p = engine.processorOf(rfqId);
        assertThat(p).as("RFQ " + rfqId + " live").isNotNull();
        return p;
    }

    /// A buy: D2 offers 101, D3 102; quoting closed.
    private void buyWithTwoQuotes(final long rfqId) {
        request(rfqId, 0);
        quote(rfqId, D2, 1L, 0L, 101L);
        quote(rfqId, D3, 2L, 0L, 102L);
        closeQuoting(rfqId);
    }

    // --- the counter ---

    @Test
    @DisplayName("a counter on a buy goes to the countered dealer alone with its price side and size")
    void aCounterOnABuyGoesToTheCounteredDealerAloneWithItsPriceSideAndSize() {
        buyWithTwoQuotes(1L);
        journal.skipSeen();

        counter(1L, 1L, 0L, 100L);

        RfqEvent c = onlyCounterTo(D2);
        assertThat(c.quoteId()).isEqualTo(1L);
        assertThat(c.price()).as("Price (44)").isEqualTo(100L);
        assertThat(c.offerPrice()).as("no two-way offer").isZero();
        assertThat(c.side()).as("the requester buys").isZero();
        assertThat(c.quantity()).as("the size the quote trades").isEqualTo(SIZE);
        assertThat(c.text()).isEqualTo("Counter");
        assertThat(c.counterpartyId()).as("no one named").isZero();
        assertThat(to(D3)).as("the other dealer is told nothing").isEmpty();
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);
    }

    @Test
    @DisplayName("a counter on a sell carries its bid and a two-way counter the one price of the side it names")
    void aCounterOnASellCarriesItsBidAndATwoWayCounterTheOnePriceOfItsSide() {
        request(1L, 1);
        quote(1L, D2, 1L, 99L, 0L);
        closeQuoting(1L);
        counter(1L, 1L, 98L, 0L);
        assertThat(onlyCounterTo(D2).price()).isEqualTo(98L);
        assertThat(onlyCounterTo(D2).side()).isEqualTo(1);

        // T-0312 (RQ-12): a two-way counter names its side; the other side's price is not passed on.
        request(2L, 2);
        quote(2L, D3, 2L, 99L, 101L);
        closeQuoting(2L);
        counter(2L, 2L, 100L, 100L + 2, 0L, RfqCommand.RESPONSE_SIDE_BUY);
        RfqEvent buying = onlyCounterTo(D3);
        assertThat(buying.price()).as("its offer, the price it buys at").isEqualTo(102L);
        assertThat(buying.offerPrice()).as("no second price").isZero();
        assertThat(buying.side()).as("the side the requester trades: buy").isZero();
        accept(2L, D3, 2L);
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).singleElement().satisfies(fill -> {
            assertThat(fill.side()).as("the requester bought").isZero();
            assertThat(fill.price()).isEqualTo(102L);
        });
        assertThat(events(RfqEvent.TRADE_EXECUTED, D3)).singleElement()
                .satisfies(fill -> assertThat(fill.side()).as("the dealer sold").isEqualTo(1));

        request(3L, 2);
        quote(3L, D5, 3L, 99L, 101L);
        closeQuoting(3L);
        counter(3L, 3L, 100L, 100L + 2, 0L, RfqCommand.RESPONSE_SIDE_SELL);
        RfqEvent selling = onlyCounterTo(D5);
        assertThat(selling.price()).as("its bid, the price it sells at").isEqualTo(100L);
        assertThat(selling.offerPrice()).isZero();
        assertThat(selling.side()).isEqualTo(1);
    }

    @Test
    @DisplayName("a two-way counter naming no side is refused, and the quote can still be countered")
    void aTwoWayCounterNamingNoSideIsRefused() {
        request(1L, 2);
        quote(1L, D2, 1L, 99L, 101L);
        closeQuoting(1L);
        counter(1L, 1L, 100L, 100L);
        assertThat(events(RfqEvent.DEALER_NOTICE, D2)).as("nothing passed on").isEmpty();
        assertThat(lastCounterReport().status()).isEqualTo(RfqEventPublisher.QS_REJECTED);
        assertThat(lastCounterReport().text()).isEqualTo(RfqProcessor.SIDE_REQUIRED);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);

        counter(1L, 1L, 100L, 100L, 0L, RfqCommand.RESPONSE_SIDE_SELL);
        assertThat(onlyCounterTo(D2).price()).isEqualTo(100L);
    }

    @Test
    @DisplayName("refusals of a counter go to the requester with its counter's reference")
    void refusalsOfACounterGoToTheRequesterWithItsCountersReference() {
        buyWithTwoQuotes(1L);
        counter(1L, 9L, 0L, 100L);
        assertThat(lastCounterReport().text()).isEqualTo("Quote no longer active");
        assertThat(lastCounterReport().status()).isEqualTo(5);

        counter(1L, 1L, 0L, 100L, SIZE + 1);
        assertThat(lastCounterReport().text()).isEqualTo("OrderQty (38) is above the quote's size, 100");

        counter(1L, 1L, 0L, 0L);
        assertThat(lastCounterReport().text()).isEqualTo("The counter has no price on the side the requester trades");

        counter(1L, 1L, 0L, 100L);
        counter(1L, 2L, 0L, 100L);
        assertThat(lastCounterReport().text()).isEqualTo("Counter already outstanding");

        decline(1L, D2, 1L);
        counter(1L, 1L, 0L, 100L);
        assertThat(lastCounterReport().text()).as("one round").isEqualTo("A dealer is countered once per RFQ");
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
    }

    @Test
    @DisplayName("a counter is refused when negotiation is off")
    void aCounterIsRefusedWhenNegotiationIsOff() {
        engine = engine(false, 0, 0);
        buyWithTwoQuotes(1L);

        counter(1L, 1L, 0L, 100L);

        assertThat(lastCounterReport().text()).isEqualTo("Negotiation not enabled");
        assertThat(events(RfqEvent.DEALER_NOTICE, D2)).isEmpty();
    }

    @Test
    @DisplayName("an indicative quote cannot be countered")
    void anIndicativeQuoteCannotBeCountered() {
        TestRfqCommand r = TestRfqCommand.quoteRequest(1L, REQUESTER, INSTRUMENT, 0, SIZE);
        r.quoteType = 0; // indicative quotes taken
        engine.onCommand(r);
        quote(1L, D2, 1L, 0L, 101L, 0);
        quote(1L, D3, 2L, 0L, 102L);
        closeQuoting(1L);

        counter(1L, 1L, 0L, 100L);

        assertThat(lastCounterReport().text()).isEqualTo("Cannot counter an indicative quote");
    }

    @Test
    @DisplayName("a counter on a quote past its valid until time is refused and the quote expires")
    void aCounterOnAQuotePastItsValidUntilTimeIsRefusedAndTheQuoteExpires() {
        request(1L, 0);
        TestRfqCommand q = TestRfqCommand.quote(1L, D2, 1L, 0L, 101L, SIZE, 1);
        q.dealerId = D2;
        q.expireTimeMs = START + 5_000L;
        engine.onCommand(q);
        quote(1L, D3, 2L, 0L, 102L);
        closeQuoting(1L);
        now.set(START + 6_000L);

        counter(1L, 1L, 0L, 100L);

        assertThat(lastCounterReport().text()).isEqualTo("Quote no longer active: its ValidUntilTime has passed");
        assertThat(events(RfqEvent.QUOTE_EXPIRED, D2)).hasSize(1);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
    }

    // --- the dealer's answers ---

    @Test
    @DisplayName("the dealer accepting trades at the counter's price and the others are told done away")
    void theDealerAcceptingTradesAtTheCountersPriceAndTheOthersAreToldDoneAway() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        accept(1L, D2, 1L);

        RfqEvent requesterFill = events(RfqEvent.TRADE_EXECUTED, REQUESTER).get(0);
        RfqEvent dealerFill = events(RfqEvent.TRADE_EXECUTED, D2).get(0);
        assertThat(requesterFill.price()).as("the counter's price").isEqualTo(100L);
        assertThat(requesterFill.side()).isZero();
        assertThat(requesterFill.requestRef()).as("the requester's counter").isEqualTo(COUNTER_REF);
        assertThat(dealerFill.price()).isEqualTo(100L);
        assertThat(dealerFill.side()).isEqualTo(1);
        assertThat(dealerFill.requestRef()).as("the dealer's accept").isEqualTo(ACCEPT_REF);
        assertThat(dealerFill.tradeId()).isEqualTo(requesterFill.tradeId());
        assertThat(events(RfqEvent.DEALER_NOTICE, D3)).singleElement()
                .satisfies(n -> assertThat(n.status()).as("done away").isEqualTo(5));
        assertThat(engine.processorOf(1L)).as("the RFQ has ended").isNull();
        RfqBestExecutionView record = bestExecution();
        assertThat(record.executedQuoteId()).isEqualTo(1L);
        assertThat(record.tradePrice()).as("the counter's price, the quote listed at its own").isEqualTo(100L);
    }

    @Test
    @DisplayName("an accept with a price that is not the counter's is refused and the counter stands")
    void anAcceptWithAPriceThatIsNotTheCountersIsRefusedAndTheCounterStands() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        dealerAnswer(1L, D2, 1L, RfqCommand.RESPONSE_DEALER_ACCEPTS, 99L);

        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).last().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(1L);
            assertThat(e.status()).isEqualTo(5);
            assertThat(e.text()).isEqualTo("Price (44) is not the counter's price");
        });
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).isEmpty();
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);
        accept(1L, D2, 1L);
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).hasSize(1);
    }

    @Test
    @DisplayName("an answer with no counter outstanding is refused about the dealer's quote")
    void anAnswerWithNoCounterOutstandingIsRefusedAboutTheDealersQuote() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        accept(1L, D3, 2L);
        decline(1L, D3, 2L);

        assertThat(events(RfqEvent.QUOTE_STATUS, D3)).filteredOn(e -> e.status() == 5)
                .extracting(RfqEvent::text).containsExactly("No counter outstanding on this quote",
                        "No counter outstanding on this quote");
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);
    }

    @Test
    @DisplayName("an answer on an RFQ that has ended is refused about the dealer's quote")
    void anAnswerOnAnRfqThatHasEndedIsRefusedAboutTheDealersQuote() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);
        hit(1L, 2L);

        accept(1L, D2, 1L);

        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).last().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(1L);
            assertThat(e.status()).isEqualTo(5);
            assertThat(e.text()).isEqualTo("The RFQ has ended");
        });
    }

    @Test
    @DisplayName("the dealer declining leaves its quote standing and the RFQ presented")
    void theDealerDecliningLeavesItsQuoteStandingAndTheRfqPresented() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        decline(1L, D2, 1L);

        RfqEvent report = lastCounterReport();
        assertThat(report.quoteId()).as("the countered quote").isEqualTo(1L);
        assertThat(report.status()).as("live").isZero();
        assertThat(report.text()).isEqualTo("Counter declined: the quote stands");
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        hit(1L, 1L);
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).singleElement()
                .satisfies(f -> assertThat(f.price()).as("the quote's own price").isEqualTo(101L));
    }

    @Test
    @DisplayName("a re-quote replaces the countered quote and is shown with the counter's reference")
    void aReQuoteReplacesTheCounteredQuoteAndIsShownWithTheCountersReference() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);
        journal.skipSeen();

        quote(1L, D2, 3L, 0L, 100L + 1, RfqProcessor.QUOTE_TYPE_COUNTER);

        assertThat(events(RfqEvent.QUOTE_STATUS, REQUESTER)).anySatisfy(e -> {
            assertThat(e.quoteId()).isEqualTo(1L);
            assertThat(e.status()).as("removed").isEqualTo(6);
            assertThat(e.text()).isEqualTo("Quote revised by the dealer");
        });
        assertThat(events(RfqEvent.QUOTE_PRESENTED, REQUESTER)).singleElement().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(3L);
            assertThat(e.offerPrice()).isEqualTo(101L);
            assertThat(e.quoteType()).as("as the dealer sent it").isEqualTo(3);
            assertThat(e.requestRef()).as("the counter it answers").isEqualTo(COUNTER_REF);
        });
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        counter(1L, 3L, 0L, 100L);
        assertThat(lastCounterReport().text()).as("one round").isEqualTo("A dealer is countered once per RFQ");
        hit(1L, 3L);
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).singleElement()
                .satisfies(f -> assertThat(f.price()).isEqualTo(101L));
    }

    @Test
    @DisplayName("a re-quote is taken whatever allow dealer quote update says and an indicative one is refused")
    void aReQuoteIsTakenWhateverAllowDealerQuoteUpdateSaysAndAnIndicativeOneIsRefused() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        quote(1L, D2, 3L, 0L, 101L, 0);
        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqProcessor.INDICATIVE_ANSWER_REFUSED));
        assertThat(processor(1L).state()).as("the counter stands").isEqualTo(RfqSessionState.NEGOTIATING);

        quote(1L, D2, 4L, 0L, 101L);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        assertThat(events(RfqEvent.QUOTE_PRESENTED, REQUESTER)).last()
                .satisfies(e -> assertThat(e.quoteId()).isEqualTo(4L));
    }

    @Test
    @DisplayName("quote type 3 outside a counter is refused and other dealers may not quote once quoting closed")
    void quoteType3OutsideACounterIsRefusedAndOtherDealersMayNotQuoteOnceQuotingClosed() {
        request(1L, 0);
        quote(1L, D2, 1L, 0L, 101L, RfqProcessor.QUOTE_TYPE_COUNTER);
        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqProcessor.COUNTER_TYPE_REFUSED));
        quote(1L, D2, 2L, 0L, 101L);
        quote(1L, D3, 3L, 0L, 102L);
        closeQuoting(1L);
        counter(1L, 2L, 0L, 100L);

        quote(1L, D5, 4L, 0L, 99L);

        assertThat(events(RfqEvent.QUOTE_STATUS, D5)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Quote window has closed"));
    }

    @Test
    @DisplayName("the countered quote cannot be hit but another can while negotiating")
    void theCounteredQuoteCannotBeHitButAnotherCanWhileNegotiating() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        hit(1L, 1L);
        assertThat(events(RfqEvent.RESPONSE_REJECTED, REQUESTER)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqProcessor.COUNTERED_HIT_REFUSED));

        hit(1L, 2L);
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).singleElement()
                .satisfies(f -> assertThat(f.price()).isEqualTo(102L));
        assertThat(events(RfqEvent.DEALER_NOTICE, D2)).filteredOn(n -> n.status() == 5)
                .as("the countered dealer told done away").hasSize(1);
    }

    @Test
    @DisplayName("withdrawing the countered quote ends the counter and the RFQ when nothing else is left")
    void withdrawingTheCounteredQuoteEndsTheCounterAndTheRfqWhenNothingElseIsLeft() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);
        TestRfqCommand cancel = new TestRfqCommand();
        cancel.commandType = 3;
        cancel.sessionId = D2;
        cancel.rfqId = 1L;
        cancel.quoteId = 1L;
        engine.onCommand(cancel);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);

        cancel.sessionId = D3;
        cancel.quoteId = 2L;
        engine.onCommand(cancel);
        assertThat(engine.processorOf(1L)).as("no tradeable quote left").isNull();
    }

    @Test
    @DisplayName("the countered quote alone keeps the RFQ negotiating")
    void theCounteredQuoteAloneKeepsTheRfqNegotiating() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);
        TestRfqCommand cancel = new TestRfqCommand();
        cancel.commandType = 3;
        cancel.sessionId = D3;
        cancel.rfqId = 1L;
        cancel.quoteId = 2L;
        engine.onCommand(cancel);

        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);
        accept(1L, D2, 1L);
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).hasSize(1);
    }

    @Test
    @DisplayName("an accept after the quote's valid until time is refused and the quote expires")
    void anAcceptAfterTheQuotesValidUntilTimeIsRefusedAndTheQuoteExpires() {
        request(1L, 0);
        TestRfqCommand q = TestRfqCommand.quote(1L, D2, 1L, 0L, 101L, SIZE, 1);
        q.dealerId = D2;
        q.expireTimeMs = START + 5_000L;
        engine.onCommand(q);
        quote(1L, D3, 2L, 0L, 102L);
        closeQuoting(1L);
        counter(1L, 1L, 0L, 100L);
        now.set(START + 6_000L);

        accept(1L, D2, 1L);

        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).anySatisfy(e ->
                assertThat(e.text()).isEqualTo("Quote no longer active: its ValidUntilTime has passed"));
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).isEmpty();
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
    }

    @Test
    @DisplayName("another quote expiring leaves the RFQ negotiating")
    void anotherQuoteExpiringLeavesTheRfqNegotiating() {
        request(1L, 0);
        quote(1L, D2, 1L, 0L, 101L);
        TestRfqCommand q = TestRfqCommand.quote(1L, D3, 2L, 0L, 102L, SIZE, 1);
        q.dealerId = D3;
        q.expireTimeMs = START + 5_000L;
        engine.onCommand(q);
        closeQuoting(1L);
        counter(1L, 1L, 0L, 100L);

        now.set(START + 5_000L); // T-0361: a quote's timer expires it only once its ValidUntilTime has passed
        engine.onCommand(timer(1L, 2L, 2 /* QUOTE_EXPIRED */));

        assertThat(events(RfqEvent.QUOTE_EXPIRED, D3)).hasSize(1);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);
    }

    @Test
    @DisplayName("the requester passing during a counter ends the RFQ and tells every dealer")
    void theRequesterPassingDuringACounterEndsTheRfqAndTellsEveryDealer() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        engine.onCommand(TestRfqCommand.requesterPass(1L, REQUESTER));

        assertThat(engine.processorOf(1L)).isNull();
        for (final int dealer : new int[] {D2, D3}) {
            assertThat(events(RfqEvent.DEALER_NOTICE, dealer)).filteredOn(n -> n.status() == 6)
                    .as("QuoteResponse 6 to " + dealer).hasSize(1);
        }
    }

    @Test
    @DisplayName("the countered dealer going down withdraws its quote and ends the counter")
    void theCounteredDealerGoingDownWithdrawsItsQuoteAndEndsTheCounter() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);
        TestRfqCommand down = new TestRfqCommand();
        down.commandType = 7;
        down.sessionId = 77;
        down.dealerId = D2;
        down.side = 1; // rfq-cancel-on-disconnect on
        engine.onCommand(down);

        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        assertThat(events(RfqEvent.QUOTE_STATUS, REQUESTER)).anySatisfy(e -> {
            assertThat(e.quoteId()).isEqualTo(1L);
            assertThat(e.status()).as("removed").isEqualTo(6);
        });
        hit(1L, 2L);
        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).hasSize(1);
    }

    @Test
    @DisplayName("while quoting is open during a counter a quote valid past the RFQ's ExpireTime is refused "
            + "under END_AT_CLOSE")
    void whileQuotingIsOpenDuringACounterAQuoteValidPastTheRfqsExpireTimeIsRefused() {
        engine.setDealerPolicy(new RfqEngineTestSupport.QuoteLifePolicy(RfqQuoteLife.END_AT_CLOSE));
        request(1L, 0);
        quote(1L, D2, 1L, 0L, 101L);
        counter(1L, 1L, 0L, 100L);
        TestRfqCommand late = TestRfqCommand.quote(1L, D3, 2L, 0L, 102L, SIZE, 1);
        late.dealerId = D3;
        late.expireTimeMs = START + (WINDOW_SECONDS + 10) * 1000L;

        engine.onCommand(late);

        assertThat(events(RfqEvent.QUOTE_STATUS, D3)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("ValidUntilTime (62) is after the RFQ's ExpireTime"));
    }

    /// T-0361: under the default quote life, PAST_CLOSE, the same quote is taken during the counter.
    @Test
    @DisplayName("while quoting is open during a counter a quote valid past the RFQ's ExpireTime is taken "
            + "under PAST_CLOSE")
    void whileQuotingIsOpenDuringACounterAQuoteValidPastTheRfqsExpireTimeIsTakenUnderPastClose() {
        request(1L, 0);
        quote(1L, D2, 1L, 0L, 101L);
        counter(1L, 1L, 0L, 100L);
        TestRfqCommand late = TestRfqCommand.quote(1L, D3, 2L, 0L, 102L, SIZE, 1);
        late.dealerId = D3;
        late.expireTimeMs = START + (WINDOW_SECONDS + 10) * 1000L;

        engine.onCommand(late);

        assertThat(events(RfqEvent.QUOTE_STATUS, D3)).noneSatisfy(e -> assertThat(e.status()).isEqualTo(5));
        assertThat(events(RfqEvent.QUOTE_PRESENTED, REQUESTER)).anySatisfy(e ->
                assertThat(e.quoteId()).isEqualTo(2L));
    }

    @Test
    @DisplayName("a W-2 threshold reached during a counter closes quoting and leaves the RFQ negotiating")
    void aW2ThresholdReachedDuringACounterClosesQuotingAndLeavesTheRfqNegotiating() {
        engine = engine(true, 0, 0, new MinDealerWindowStrategy(2, WINDOW_SECONDS, clock));
        request(1L, 0);
        quote(1L, D2, 1L, 0L, 101L);
        counter(1L, 1L, 0L, 100L);

        quote(1L, D3, 2L, 0L, 102L); // the second tradeable quote reaches the threshold
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);
        quote(1L, D5, 3L, 0L, 99L);
        assertThat(events(RfqEvent.QUOTE_STATUS, D5)).last()
                .satisfies(e -> assertThat(e.text()).as("quoting closed").isEqualTo("Quote window has closed"));

        decline(1L, D2, 1L);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
    }

    @Test
    @DisplayName("a line of a list is countered and accepted and the other line is untouched")
    void aLineOfAListIsCounteredAndAcceptedAndTheOtherLineIsUntouched() {
        engine.onCommand(TestRfqCommand.quoteList(90L, REQUESTER).line(11L, INSTRUMENT, 0, SIZE)
                .line(12L, INSTRUMENT_2, 0, SIZE));
        quote(11L, D2, 1L, 0L, 101L);
        quote(12L, D2, 2L, 0L, 201L);
        closeQuoting(11L);
        closeQuoting(12L);

        counter(11L, 1L, 0L, 100L);
        accept(11L, D2, 1L);

        assertThat(events(RfqEvent.TRADE_EXECUTED, REQUESTER)).singleElement().satisfies(f -> {
            assertThat(f.rfqId()).isEqualTo(11L);
            assertThat(f.price()).isEqualTo(100L);
        });
        assertThat(processor(12L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
    }

    // --- the risk check on an accept ---

    @Test
    @DisplayName("an accept the requester's risk refuses tells the dealer a neutral text and ends the counter")
    void anAcceptTheRequestersRiskRefusesTellsTheDealerANeutralTextAndEndsTheCounter() {
        engine.setRiskCheck(new Refuse(RfqRiskCheck.REQUESTER_LIMIT, "Position limit exceeded"), false);
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        accept(1L, D2, 1L);

        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("The counter could not be traded"));
        assertThat(lastCounterReport().text()).isEqualTo("Counter ended: Position limit exceeded");
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        assertThat(processor(1L).quoteCollector().getByQuoteId(1L)).isNotNull()
                .satisfies(e -> assertThat(e.isTradeable()).as("the quote stands").isTrue());
    }

    @Test
    @DisplayName("an accept a blocked dealer makes withdraws its quote and never tells the requester why")
    void anAcceptABlockedDealerMakesWithdrawsItsQuoteAndNeverTellsTheRequesterWhy() {
        engine.setRiskCheck(new Refuse(RfqRiskCheck.DEALER_BLOCKED, "Kill switch active"), false);
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        accept(1L, D2, 1L);

        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).extracting(RfqEvent::text)
                .contains("Kill switch active", RfqProcessor.WITHDRAWN_BY_VENUE);
        assertThat(lastCounterReport().text()).isEqualTo("Counter ended: the counter could not be traded");
        assertThat(processor(1L).quoteCollector().getByQuoteId(1L)).satisfies(e ->
                assertThat(e == null || !e.isActive()).as("withdrawn by the venue").isTrue());
    }

    @Test
    @DisplayName("under withdraw quote an accept the dealer's limits refuse withdraws its quote")
    void underWithdrawQuoteAnAcceptTheDealersLimitsRefuseWithdrawsItsQuote() {
        engine.setRiskCheck(new Refuse(RfqRiskCheck.DEALER_LIMIT, RfqRiskCheck.DEALER_LIMIT_TEXT), true);
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        accept(1L, D2, 1L);

        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).extracting(RfqEvent::text)
                .contains(RfqRiskCheck.DEALER_LIMIT_TEXT, RfqProcessor.WITHDRAWN_BY_VENUE);
        assertThat(lastCounterReport().text()).isEqualTo("Counter ended: the counter could not be traded");
        assertThat(processor(1L).quoteCollector().getByQuoteId(1L)).satisfies(e ->
                assertThat(e == null || !e.isActive()).as("withdrawn by the venue").isTrue());
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
    }

    // --- timers ---

    @Test
    @DisplayName("the reply window ends the counter tells both sides and re-arms the selection timer")
    void theReplyWindowEndsTheCounterTellsBothSidesAndReArmsTheSelectionTimer() {
        engine = engine(true, 30, 5);
        buyWithTwoQuotes(1L); // the selection timer armed for START + 30 s
        now.set(START + 20_000L);
        counter(1L, 1L, 0L, 100L); // its reply window to START + 25 s

        List<RfqCommand> reply = fireTimersAt(START + 25_001L);
        assertThat(reply).singleElement().satisfies(t -> {
            assertThat(t.timerType()).isEqualTo(TIMER_NEGOTIATION);
            assertThat(t.quoteId()).as("the countered quote").isEqualTo(1L);
        });
        assertThat(lastCounterReport().text()).isEqualTo(RfqProcessor.COUNTER_EXPIRED);
        assertThat(lastCounterReport().quoteId()).isEqualTo(1L);
        assertThat(events(RfqEvent.QUOTE_STATUS, D2)).last().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(1L);
            assertThat(e.status()).isZero();
            assertThat(e.text()).isEqualTo(RfqProcessor.COUNTER_EXPIRED);
        });
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);

        // The selection timer armed before the counter fires, stale: the RFQ goes on.
        assertThat(fireTimersAt(START + 30_001L)).singleElement()
                .satisfies(t -> assertThat(t.timerType()).isEqualTo(TIMER_SELECTION));
        assertThat(engine.processorOf(1L)).as("a stale selection timer").isNotNull();

        // The fresh one runs its full 30 s from the counter's end.
        fireTimersAt(START + 55_000L);
        assertThat(engine.processorOf(1L)).as("not yet").isNotNull();
        fireTimersAt(START + 55_002L);
        assertThat(engine.processorOf(1L)).as("the selection timeout ended it").isNull();
    }

    @Test
    @DisplayName("with no reply window of its own a counter gets the selection timeout's")
    void withNoReplyWindowOfItsOwnACounterGetsTheSelectionTimeouts() {
        engine = engine(true, 30, 0);
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);

        List<RfqCommand> fired = fireTimersAt(START + 30_001L);

        assertThat(fired).anySatisfy(t -> {
            assertThat(t.timerType()).isEqualTo(TIMER_NEGOTIATION);
            assertThat(t.quoteId()).as("the countered quote").isEqualTo(1L);
        });
        assertThat(lastCounterReport().text()).isEqualTo(RfqProcessor.COUNTER_EXPIRED);
    }

    @Test
    @DisplayName("a reply timer for a counter that has ended does nothing")
    void aReplyTimerForACounterThatHasEndedDoesNothing() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);
        decline(1L, D2, 1L);
        counter(1L, 2L, 0L, 101L);
        int before = journal.all().size();

        engine.onCommand(timer(1L, 1L, TIMER_NEGOTIATION));

        assertThat(journal.all()).hasSize(before);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);
        assertThat(processor(1L).counterQuoteId()).isEqualTo(2L);
    }

    // --- while quoting is open ---

    @Test
    @DisplayName("under live a counter may come while quoting is open and returns the RFQ to open")
    void underLiveACounterMayComeWhileQuotingIsOpenAndReturnsTheRfqToOpen() {
        request(1L, 0);
        quote(1L, D2, 1L, 0L, 101L);
        counter(1L, 1L, 0L, 100L);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);

        quote(1L, D3, 2L, 0L, 102L);
        assertThat(events(RfqEvent.QUOTE_PRESENTED, REQUESTER)).as("other dealers still quote")
                .anySatisfy(e -> assertThat(e.quoteId()).isEqualTo(2L));

        decline(1L, D2, 1L);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.OPEN);
    }

    @Test
    @DisplayName("quoting closing during a counter leaves the RFQ negotiating until the counter ends")
    void quotingClosingDuringACounterLeavesTheRfqNegotiatingUntilTheCounterEnds() {
        request(1L, 0);
        quote(1L, D2, 1L, 0L, 101L);
        quote(1L, D3, 2L, 0L, 102L);
        counter(1L, 1L, 0L, 100L);

        closeQuoting(1L);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.NEGOTIATING);
        quote(1L, D5, 3L, 0L, 99L);
        assertThat(events(RfqEvent.QUOTE_STATUS, D5)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Quote window has closed"));

        decline(1L, D2, 1L);
        assertThat(processor(1L).state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
    }

    @Test
    @DisplayName("under sealed a counter before quoting closes is refused")
    void underSealedACounterBeforeQuotingClosesIsRefused() {
        engine.setSealedPresentation(instrument -> true);
        request(1L, 0);
        quote(1L, D2, 1L, 0L, 101L);

        counter(1L, 1L, 0L, 100L);

        assertThat(lastCounterReport().text()).isEqualTo("Quotes are shown when quoting closes");
    }

    // --- status ---

    @Test
    @DisplayName("a status answer about the countered quote says so and gives the dealer the counter's price")
    void aStatusAnswerAboutTheCounteredQuoteSaysSoAndGivesTheDealerTheCountersPrice() {
        buyWithTwoQuotes(1L);
        counter(1L, 1L, 0L, 100L);
        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.rfqId = 1L;

        status.sessionId = D2;
        status.dealerId = D2;
        engine.onCommand(status);
        status.sessionId = REQUESTER;
        status.dealerId = 0;
        engine.onCommand(status);

        assertThat(events(RfqEvent.STATUS_REPORT, D2)).filteredOn(e -> e.quoteId() == 1L).singleElement()
                .satisfies(e -> {
                    assertThat(e.text()).isEqualTo(RfqProcessor.COUNTER_OUTSTANDING);
                    assertThat(e.counterPrice()).isEqualTo(100L);
                    assertThat(e.offerPrice()).as("the quote's own").isEqualTo(101L);
                });
        assertThat(events(RfqEvent.STATUS_REPORT, REQUESTER)).filteredOn(e -> e.quoteId() == 1L).singleElement()
                .satisfies(e -> {
                    assertThat(e.text()).isEqualTo(RfqProcessor.COUNTER_OUTSTANDING);
                    assertThat(e.counterPrice()).isZero();
                });
    }

    private RfqBestExecutionView bestExecution() {
        return journal.all().stream().filter(e -> e.eventType() == RfqEvent.BEST_EXECUTION)
                .map(RfqEvent::bestExecution).filter(java.util.Objects::nonNull).reduce((a, b) -> b)
                .orElseThrow(() -> new AssertionError("no best-execution record"));
    }

    /// A risk check refusing every trade with `verdict` and `text`.
    private record Refuse(int verdict, String text) implements RfqRiskCheck {
        @Override
        public int check(final int instrumentId, final int requesterId, final int requesterFirmId,
                         final int requesterAccountId, final int requesterSide, final int dealerId,
                         final int dealerAccountId, final long price, final long quantity) {
            return verdict;
        }

        @Override public String refusal() { return text; }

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
}
