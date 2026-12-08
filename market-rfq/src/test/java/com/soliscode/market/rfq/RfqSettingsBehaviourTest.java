/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0304 (RQ-4): the RFQ engine does what its settings say. The quantity policy (Feature 011
/// Rule TE-4) at quoting, execution and AUTO_BEST ranking; negotiation off unless allowed
/// (Rule NEG-0); and the dealer list resolved when each RFQ opens: a change takes effect for the
/// next RFQ, "every dealer" means every dealer logged on, and a requester is never invited to its
/// own RFQ.
@Tag("unit")
class RfqSettingsBehaviourTest {

    private static final int REQUESTER = 1;
    private static final int DEALER_A = 0x10000001;
    private static final int DEALER_B = 0x10000002;
    private static final int DEALER_C = 0x10000003;
    private static final int INSTRUMENT = 100;
    private static final long START = 1_800_000_000_000L;
    private static final int WINDOW_SECONDS = 30;
    private static final long REQUESTED = 100L;
    private static final long OFFER = 100_000L;

    private static final int EXACT = 0;
    private static final int DEALER_QUANTITY = 1;
    private static final int MINIMUM = 2;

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
    private TestRfqEngine engine;

    private TestRfqEngine engine(final int quantityPolicy, final boolean autoBest, final boolean allowNegotiation,
                             final QuoteSelectionStrategy selection, final DealerRouter router) {
        RfqTradeReporter tradeReporter = RfqTradeReporter.none();
        return new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(WINDOW_SECONDS, null, clock), selection,
                router, tradeReporter, null, timerPublisher,
                new QuoteTypeEnforcer(false, 1), 4, true, allowNegotiation, quantityPolicy,
                autoBest ? 1 : 0, 0, 0, 120L, clock);
    }

    private static DealerRouter twoDealers() {
        return new DealerRouter(Map.of(INSTRUMENT, new int[] {DEALER_A, DEALER_B}), new int[0]);
    }

    private void open(final long rfqId) {
        engine.onCommand(TestRfqCommand.quoteRequest(rfqId, REQUESTER, INSTRUMENT, 0 /* buy */, REQUESTED));
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long offer, final long size) {
        engine.onCommand(TestRfqCommand.quote(rfqId, dealer, quoteId, offer - 1_000L, offer, size, 1));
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

    private CapturedEvent fillTo(final int session) {
        return publisher.eventsByMethod("TradeExecuted").stream()
                .filter(e -> e.targetSessionId() == session).findFirst().orElseThrow();
    }

    private void sessionUp(final int dealer) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 8;
        c.sessionId = 50 + (dealer & 0xFF);
        c.dealerId = dealer;
        engine.onCommand(c);
    }

    // --- quantity-matching (Rule TE-4) ---

    @Test
    @DisplayName("exact refuses a quote of another size and trades the requested quantity")
    void exactRefusesAQuoteOfAnotherSizeAndTradesTheRequestedQuantity() {
        engine = engine(EXACT, false, false, new BestPriceStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, 60L);
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Quoted quantity must match requested quantity"));

        quote(1, DEALER_B, 12, OFFER, REQUESTED);
        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 12));
        assertThat(fillTo(REQUESTER).quantity()).isEqualTo(REQUESTED);
    }

    @Test
    @DisplayName("dealer quantity trades the quotes size on both sides")
    void dealerQuantityTradesTheQuotesSizeOnBothSides() {
        engine = engine(DEALER_QUANTITY, false, false, new BestPriceStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, 60L);
        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));

        assertThat(fillTo(REQUESTER).quantity()).isEqualTo(60L);
        assertThat(fillTo(DEALER_A).quantity()).isEqualTo(60L);
    }

    @Test
    @DisplayName("dealer quantity trades an over quote at its size")
    void dealerQuantityTradesAnOverQuoteAtItsSize() {
        engine = engine(DEALER_QUANTITY, false, false, new BestPriceStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, 150L);
        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));

        assertThat(fillTo(REQUESTER).quantity()).isEqualTo(150L);
    }

    @Test
    @DisplayName("minimum caps an over quote at the requested quantity")
    void minimumCapsAnOverQuoteAtTheRequestedQuantity() {
        engine = engine(MINIMUM, false, false, new BestPriceStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, 150L);
        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));

        assertThat(fillTo(REQUESTER).quantity()).isEqualTo(REQUESTED);
        assertThat(fillTo(DEALER_A).quantity()).isEqualTo(REQUESTED);
    }

    @Test
    @DisplayName("minimum trades an under quote at its size")
    void minimumTradesAnUnderQuoteAtItsSize() {
        engine = engine(MINIMUM, false, false, new BestPriceStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, 40L);
        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));

        assertThat(fillTo(REQUESTER).quantity()).isEqualTo(40L);
    }

    @Test
    @DisplayName("a quote without a size is for the requested size under every policy")
    void aQuoteWithoutASizeIsForTheRequestedSizeUnderEveryPolicy() {
        // T-0312 (api-contracts, Quote: "Absent: the requested quantity"); it was taken as 0 and refused.
        for (final int policy : new int[] {EXACT, DEALER_QUANTITY, MINIMUM}) {
            publisher.events().clear();
            engine = engine(policy, false, false, new BestPriceStrategy(), twoDealers());
            open(1);
            quote(1, DEALER_A, 11, OFFER, 0L);

            assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).as("policy " + policy).last()
                    .satisfies(e -> assertThat(e.status()).isZero());
            engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));
            assertThat(fillTo(REQUESTER).quantity()).as("policy " + policy).isEqualTo(REQUESTED);
        }
    }

    @Test
    @DisplayName("under minimum auto best ranks sizes capped at the request")
    void underMinimumAutoBestRanksSizesCappedAtTheRequest() {
        // Same price; uncapped, B's 150 beats A's 120. Under MINIMUM both count as 100, so the
        // earlier quote, A's, wins.
        engine = engine(MINIMUM, true, false, new BestPriceAndSizeStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, 120L);
        quote(1, DEALER_B, 12, OFFER, 150L);
        closeQuoting();

        assertThat(fillTo(DEALER_A).quantity()).isEqualTo(REQUESTED);
        assertThat(publisher.eventsByMethod("TradeExecuted"))
                .noneMatch(e -> e.targetSessionId() == DEALER_B);
    }

    @Test
    @DisplayName("under dealer quantity auto best ranks the full sizes")
    void underDealerQuantityAutoBestRanksTheFullSizes() {
        engine = engine(DEALER_QUANTITY, true, false, new BestPriceAndSizeStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, 120L);
        quote(1, DEALER_B, 12, OFFER, 150L);
        closeQuoting();

        assertThat(fillTo(DEALER_B).quantity()).isEqualTo(150L);
    }

    // --- allow-negotiation (Rule NEG-0) ---

    @Test
    @DisplayName("a counter is refused when negotiation is not allowed")
    void aCounterIsRefusedWhenNegotiationIsNotAllowed() {
        engine = engine(EXACT, false, false, new BestPriceStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, REQUESTED);
        closeQuoting();
        TestRfqCommand counter = TestRfqCommand.hitLift(1, REQUESTER, 11);
        counter.side = 1; // the engine's code for a counter
        engine.onCommand(counter);

        assertThat(publisher.eventsByMethod("CounterStatus")).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Negotiation not enabled"));
        assertThat(publisher.eventsByMethod("Counter")).isEmpty();
    }

    @Test
    @DisplayName("a counter reaches the dealer when negotiation is allowed")
    void aCounterReachesTheDealerWhenNegotiationIsAllowed() {
        engine = engine(EXACT, false, true, new BestPriceStrategy(), twoDealers());
        open(1);
        quote(1, DEALER_A, 11, OFFER, REQUESTED);
        closeQuoting();
        TestRfqCommand counter = TestRfqCommand.hitLift(1, REQUESTER, 11);
        counter.side = 1;
        counter.bidPrice = OFFER - 1; // T-0357: the counter's price, on whichever side the request trades
        counter.askPrice = OFFER - 1;
        engine.onCommand(counter);

        assertThat(publisher.eventsByMethod("CounterStatus")).isEmpty();
        assertThat(publisher.eventsByMethod("Counter")).anyMatch(e -> e.targetSessionId() == DEALER_A);
    }

    // --- the dealer list, resolved when each RFQ opens ---

    @Test
    @DisplayName("a changed dealer list takes effect for the next rfq")
    void aChangedDealerListTakesEffectForTheNextRfq() {
        AtomicReference<int[]> list = new AtomicReference<>(new int[] {DEALER_A});
        engine = engine(EXACT, false, false, new BestPriceStrategy(), new DealerRouter(id -> list.get()));
        open(1);
        assertThat(invitedTo(1)).containsExactly(DEALER_A);

        list.set(new int[] {DEALER_B, DEALER_C});
        open(2);
        assertThat(invitedTo(2)).containsExactlyInAnyOrder(DEALER_B, DEALER_C);
        assertThat(invitedTo(1)).containsExactly(DEALER_A);
    }

    @Test
    @DisplayName("every dealer is every dealer logged on")
    void everyDealerIsEveryDealerLoggedOn() {
        engine = engine(EXACT, false, false, new BestPriceStrategy(),
                new DealerRouter(id -> DealerRouter.EVERY_DEALER));
        engine.setTrackDealerSessions(true);
        sessionUp(DEALER_A);
        sessionUp(DEALER_C);
        open(1);
        assertThat(invitedTo(1)).containsExactlyInAnyOrder(DEALER_A, DEALER_C);

        sessionUp(DEALER_B);
        open(2);
        assertThat(invitedTo(2)).containsExactlyInAnyOrder(DEALER_A, DEALER_B, DEALER_C);
    }

    @Test
    @DisplayName("every dealer with none logged on is refused as no market")
    void everyDealerWithNoneLoggedOnIsRefusedAsNoMarket() {
        engine = engine(EXACT, false, false, new BestPriceStrategy(),
                new DealerRouter(id -> DealerRouter.EVERY_DEALER));
        engine.setTrackDealerSessions(true);
        open(1);

        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("No eligible dealers for this instrument"));
    }

    @Test
    @DisplayName("no dealer list set to reject is refused as no market while dealers are logged on")
    void noDealerListSetToRejectIsRefusedAsNoMarketWhileDealersAreLoggedOn() {
        engine = engine(EXACT, false, false, new BestPriceStrategy(),
                new DealerRouter(id -> DealerRouter.NO_DEALER_LIST));
        engine.setTrackDealerSessions(true);
        sessionUp(DEALER_A);
        open(1);

        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(RfqEventPublisher.REJECT_NO_MARKET);
            assertThat(e.text()).isEqualTo("No dealer list for this instrument");
        });
        assertThat(invitedTo(1)).isEmpty();
    }

    @Test
    @DisplayName("a requester that may also quote is not invited to its own rfq")
    void aRequesterThatMayAlsoQuoteIsNotInvitedToItsOwnRfq() {
        engine = engine(EXACT, false, false, new BestPriceStrategy(),
                new DealerRouter(Map.of(INSTRUMENT, new int[] {DEALER_A, DEALER_B}), new int[0]));
        TestRfqCommand request = TestRfqCommand.quoteRequest(1, REQUESTER, INSTRUMENT, 0, REQUESTED);
        request.dealerId = DEALER_A; // the requester's own dealer id
        engine.onCommand(request);

        assertThat(invitedTo(1)).containsExactly(DEALER_B);
    }

    @Test
    @DisplayName("more dealers than an rfq may invite are asked in turn")
    void moreDealersThanAnRfqMayInviteAreAskedInTurn() {
        // The pool's processors invite at most 8 (market.rfq.max-dealers); 10 are eligible.
        int[] ten = new int[10];
        for (int i = 0; i < ten.length; i++) {
            ten[i] = 0x10000100 + i;
        }
        engine = engine(EXACT, false, false, new BestPriceStrategy(), new DealerRouter(id -> ten));
        java.util.Set<Integer> asked = new java.util.HashSet<>();
        for (long rfq = 1; rfq <= 4; rfq++) {
            engine.onCommand(TestRfqCommand.quoteRequest(rfq, REQUESTER, INSTRUMENT, 0, REQUESTED));
            assertThat(invitedTo(rfq)).hasSize(8);
            for (final int dealer : invitedTo(rfq)) {
                asked.add(dealer);
            }
            engine.onCommand(TestRfqCommand.requesterPass(rfq, REQUESTER));
        }
        assertThat(asked).hasSize(10);
    }

    private int[] invitedTo(final long rfqId) {
        return publisher.eventsByMethod("Invitation").stream()
                .filter(e -> e.rfqId() == rfqId).mapToInt(CapturedEvent::targetSessionId).toArray();
    }
}
