/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;

import org.assertj.core.groups.Tuple;
import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.NoopTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0301 (RQ-1): who may act on an RFQ, enforced by the engine. Only invited dealers quote,
/// only the requester responds, a dealer's QuoteCancel withdraws its own quotes only, the winning
/// dealer's fill goes to that dealer, and live RFQs per requester and instrument are capped.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqAuthorizationTest {

    private static final int REQUESTER = 1;
    private static final int DEALER = 0x10000001;
    private static final int OTHER_DEALER = 0x10000002;
    private static final int UNINVITED = 0x10000003;
    private static final int INSTRUMENT = 100;
    private static final int OTHER_INSTRUMENT = 101;

    private CapturingRfqEventPublisher publisher;
    private RfqProcessorPool pool;
    private TestRfqEngine engine;

    @BeforeEach
    void setUp() {
        publisher = new CapturingRfqEventPublisher();
        pool = new RfqProcessorPool(4, 8, new QuoteTypeEnforcer(false, 1));
        DealerRouter dealerRouter = new DealerRouter(
                Map.of(INSTRUMENT, new int[] {DEALER, OTHER_DEALER},
                        OTHER_INSTRUMENT, new int[] {DEALER, OTHER_DEALER}),
                new int[] {DEALER, OTHER_DEALER});
        RfqTradeReporter tradeReporter = RfqTradeReporter.none();
        engine = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(60), new BestPriceStrategy(),
                dealerRouter, tradeReporter, null, new RfqTimerCommandPublisher(new NoopTransport()),
                new QuoteTypeEnforcer(false, 1), 4, false, false, 0, 0, 0, 0, 60L);
    }

    private void open(final long rfqId) {
        engine.onCommand(TestRfqCommand.quoteRequest(rfqId, REQUESTER, INSTRUMENT, 0, 100L));
    }

    private void quote(final long rfqId, final int dealer, final long quoteId) {
        engine.onCommand(TestRfqCommand.quote(rfqId, dealer, quoteId, 99_000L, 100_000L, 100L, 1));
    }

    private void windowCloses(final long rfqId) {
        TestRfqCommand timer = new TestRfqCommand();
        timer.commandType = 5;
        timer.timerType = 1;
        timer.rfqId = rfqId;
        engine.onCommand(timer);
    }

    private static TestRfqCommand dealerCancel(final long rfqId, final int dealer, final long quoteId) {
        TestRfqCommand c = TestRfqCommand.requesterCancel(rfqId, dealer);
        c.quoteId = quoteId;
        return c;
    }

    @Test
    @DisplayName("an uninvited dealer cannot quote")
    void anUninvitedDealerCannotQuote() {
        open(1);
        publisher.events().clear();

        quote(1, UNINVITED, 11);

        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(UNINVITED);
            assertThat(e.status()).isEqualTo(5);
            assertThat(e.text()).isEqualTo("Not invited to quote on this RFQ");
        });
    }

    @Test
    @DisplayName("the requester is never invited to its own rfq")
    void theRequesterIsNeverInvitedToItsOwnRfq() {
        DealerRouter both = new DealerRouter(Map.of(), new int[] {REQUESTER, DEALER});
        RfqProcessor processor = new RfqProcessor(8, new QuoteTypeEnforcer(false, 1));
        processor.open(TestRfqCommand.quoteRequest(9, REQUESTER, INSTRUMENT, 0, 100L), both,
                new QuoteWindowManager(new TimerWindowStrategy(60), new RfqTimerCommandPublisher(new NoopTransport()),
                        60L),
                publisher);

        assertThat(processor.isInvited(DEALER)).isTrue();
        assertThat(processor.isInvited(REQUESTER)).isFalse();
    }

    @Test
    @DisplayName("only the requester may hit")
    void onlyTheRequesterMayHit() {
        open(1);
        quote(1, DEALER, 11);
        windowCloses(1);
        publisher.events().clear();

        engine.onCommand(TestRfqCommand.hitLift(1, OTHER_DEALER, 11));

        assertThat(publisher.eventsByMethod("TradeExecuted")).isEmpty();
        assertThat(publisher.eventsByMethod("QuoteReject")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(OTHER_DEALER);
            assertThat(e.text()).isEqualTo("Only the RFQ's requester may respond to its quotes");
        });
    }

    @Test
    @DisplayName("the winning dealers fill goes to that dealer")
    void theWinningDealersFillGoesToThatDealer() {
        open(1);
        quote(1, DEALER, 11);
        windowCloses(1);
        publisher.events().clear();

        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));

        assertThat(publisher.eventsByMethod("TradeExecuted")).extracting(CapturedEvent::targetSessionId)
                .containsExactlyInAnyOrder(REQUESTER, DEALER);
    }

    @Test
    @DisplayName("a dealer withdraws its quote and the requester is told")
    void aDealerWithdrawsItsQuoteAndTheRequesterIsTold() {
        open(1);
        quote(1, DEALER, 11);
        publisher.events().clear();

        engine.onCommand(dealerCancel(1, DEALER, 11));

        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
                .extracting(CapturedEvent::targetSessionId, CapturedEvent::quoteId, CapturedEvent::status)
                .containsExactly(
                        Tuple.tuple(DEALER, 11L, 1),
                        Tuple.tuple(REQUESTER, 11L, 6));
        windowCloses(1);
        assertThat(publisher.eventsByMethod("RfqEnded")).as("no tradeable quote left").hasSize(1);
    }

    @Test
    void aDealerCannotWithdrawAnotherDealersQuote() {
        open(1);
        quote(1, DEALER, 11);
        publisher.events().clear();

        engine.onCommand(dealerCancel(1, OTHER_DEALER, 11));

        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(OTHER_DEALER);
            assertThat(e.status()).as("Quote Not Found").isEqualTo(9);
        });
        windowCloses(1);
        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));
        assertThat(publisher.eventsByMethod("TradeExecuted")).as("the quote is still live").hasSize(2);
    }

    @Test
    @DisplayName("cancel all withdraws the dealers quotes on every rfq")
    void cancelAllWithdrawsTheDealersQuotesOnEveryRfq() {
        open(1);
        engine.onCommand(TestRfqCommand.quoteRequest(2, REQUESTER, OTHER_INSTRUMENT, 0, 100L));
        quote(1, DEALER, 11);
        quote(2, DEALER, 12);
        quote(2, OTHER_DEALER, 13);
        publisher.events().clear();

        engine.onCommand(dealerCancel(0, DEALER, 0));

        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
                .filteredOn(e -> e.targetSessionId() == DEALER)
                .extracting(CapturedEvent::quoteId, CapturedEvent::status)
                .containsExactlyInAnyOrder(Tuple.tuple(11L, 4),
                        Tuple.tuple(12L, 4));
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
                .noneMatch(e -> e.targetSessionId() == OTHER_DEALER);
    }

    @Test
    @DisplayName("live rfqs per requester and instrument are capped")
    void liveRfqsPerRequesterAndInstrumentAreCapped() {
        engine.setMaxConcurrentRfqsPerRequesterInstrument(1);
        open(1);
        publisher.events().clear();

        open(2);
        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement().satisfies(e -> assertThat(e.text())
                .isEqualTo("Concurrent RFQ limit exceeded for this requester+instrument combination"));

        publisher.events().clear();
        engine.onCommand(TestRfqCommand.quoteRequest(3, REQUESTER, OTHER_INSTRUMENT, 0, 100L));
        assertThat(publisher.eventsByMethod("RequestRejected")).as("another instrument").isEmpty();

        engine.onCommand(TestRfqCommand.requesterPass(1, REQUESTER));
        publisher.events().clear();
        open(4);
        assertThat(publisher.eventsByMethod("RequestRejected")).as("once the first has ended").isEmpty();
    }
}
