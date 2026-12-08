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

/// T-0302 (RQ-2): the messages the engine asks for. An RFQ no dealer can answer is refused; the
/// requester is acknowledged and, when quoting closes, shown every live quote; a quote must offer
/// the side the requester trades; nothing executes at price 0; and the RFQ's end reaches every
/// party with a FIX 4.4 code.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqMessagesTest {

    private static final int REQUESTER = 1;
    private static final int DEALER = 0x10000001;
    private static final int OTHER_DEALER = 0x10000002;
    private static final int INSTRUMENT = 100;
    private static final int NO_DEALERS = 999;

    private CapturingRfqEventPublisher publisher;
    private RfqProcessorPool pool;
    private TestRfqEngine engine;

    @BeforeEach
    void setUp() {
        publisher = new CapturingRfqEventPublisher();
        pool = new RfqProcessorPool(4, 8, new QuoteTypeEnforcer(false, 1));
        DealerRouter dealerRouter = new DealerRouter(
                Map.of(INSTRUMENT, new int[] {DEALER, OTHER_DEALER}, NO_DEALERS, new int[0]),
                new int[] {DEALER, OTHER_DEALER});
        RfqTradeReporter tradeReporter = RfqTradeReporter.none();
        engine = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(60), new BestPriceStrategy(),
                dealerRouter, tradeReporter, null, new RfqTimerCommandPublisher(new NoopTransport()),
                new QuoteTypeEnforcer(false, 1), 4, false, false, 0, 0, 0, 0, 60L);
    }

    private void open(final long rfqId, final int side) {
        engine.onCommand(TestRfqCommand.quoteRequest(rfqId, REQUESTER, INSTRUMENT, side, 100L));
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer) {
        engine.onCommand(TestRfqCommand.quote(rfqId, dealer, quoteId, bid, offer, 100L, 1));
    }

    private void windowCloses(final long rfqId) {
        TestRfqCommand timer = new TestRfqCommand();
        timer.commandType = 5;
        timer.timerType = 1;
        timer.rfqId = rfqId;
        engine.onCommand(timer);
    }

    @Test
    @DisplayName("an rfq no dealer can answer is refused with reason 8")
    void anRfqNoDealerCanAnswerIsRefusedWithReason8() {
        engine.onCommand(TestRfqCommand.quoteRequest(1, REQUESTER, NO_DEALERS, 0, 100L));

        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement().satisfies(e -> {
            assertThat(e.status()).as("No Market for Instrument").isEqualTo(8);
            assertThat(e.text()).isEqualTo("No eligible dealers for this instrument");
        });
        assertThat(publisher.eventsByMethod("Invitation")).isEmpty();
        assertThat(pool.available()).as("no slot used").isEqualTo(4);
    }

    @Test
    @DisplayName("the requester is acknowledged and each dealer invited")
    void theRequesterIsAcknowledgedAndEachDealerInvited() {
        open(1, 0);

        assertThat(publisher.eventsByMethod("RequestAccepted")).singleElement()
                .satisfies(e -> assertThat(e.targetSessionId()).isEqualTo(REQUESTER));
        assertThat(publisher.eventsByMethod("Invitation")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::side, CapturedEvent::quantity)
                .containsExactlyInAnyOrder(Tuple.tuple(DEALER, 0, 100L), Tuple.tuple(OTHER_DEALER, 0, 100L));
    }

    @Test
    @DisplayName("a quote without the side the requester trades is refused")
    void aQuoteWithoutTheSideTheRequesterTradesIsRefused() {
        open(1, 0);
        publisher.events().clear();

        quote(1, DEALER, 11, 99_000L, 0L);

        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(5);
            assertThat(e.text()).isEqualTo("OfferPx is required: the requester buys");
        });
    }

    @Test
    @DisplayName("under live the requester is shown each quote as it arrives")
    void underLiveTheRequesterIsShownEachQuoteAsItArrives() {
        open(1, 0);
        publisher.events().clear();

        quote(1, DEALER, 11, 99_000L, 100_000L);
        quote(1, OTHER_DEALER, 12, 98_000L, 101_000L);

        assertThat(publisher.eventsByMethod("QuotePresented"))
                .extracting(CapturedEvent::targetSessionId, CapturedEvent::quoteId, CapturedEvent::price,
                        CapturedEvent::text)
                .containsExactly(Tuple.tuple(REQUESTER, 11L, 99_000L, "offer=100000"),
                        Tuple.tuple(REQUESTER, 12L, 98_000L, "offer=101000"));
        windowCloses(1);
        assertThat(publisher.eventsByMethod("QuotePresented")).as("not shown again").hasSize(2);
    }

    @Test
    @DisplayName("under sealed the requester is shown every live quote when quoting closes")
    void underSealedTheRequesterIsShownEveryLiveQuoteWhenQuotingCloses() {
        engine.setSealedPresentation(instrumentId -> true);
        open(1, 0);
        quote(1, DEALER, 11, 99_000L, 100_000L);
        quote(1, OTHER_DEALER, 12, 98_000L, 101_000L);
        assertThat(publisher.eventsByMethod("QuotePresented")).isEmpty();

        windowCloses(1);

        assertThat(publisher.eventsByMethod("QuotePresented"))
                .extracting(CapturedEvent::targetSessionId, CapturedEvent::quoteId, CapturedEvent::price,
                        CapturedEvent::text)
                .containsExactlyInAnyOrder(Tuple.tuple(REQUESTER, 11L, 99_000L, "offer=100000"),
                        Tuple.tuple(REQUESTER, 12L, 98_000L, "offer=101000"));
    }

    @Test
    @DisplayName("the rfq trades and the other dealer is told it was done away")
    void theRfqTradesAndTheOtherDealerIsToldItWasDoneAway() {
        open(1, 0);
        quote(1, DEALER, 11, 99_000L, 100_000L);
        quote(1, OTHER_DEALER, 12, 98_000L, 101_000L);
        windowCloses(1);
        publisher.events().clear();

        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));

        assertThat(publisher.eventsByMethod("TradeExecuted")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::quoteId, CapturedEvent::price)
                .containsExactlyInAnyOrder(Tuple.tuple(REQUESTER, 11L, 100_000L), Tuple.tuple(DEALER, 11L, 100_000L));
        assertThat(publisher.eventsByMethod("DealerNotice")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(OTHER_DEALER);
            assertThat(e.status()).as("QuoteRespType 5, Done Away").isEqualTo(5);
            assertThat(e.quoteId()).isEqualTo(12L);
        });
    }

    @Test
    void nothingExecutesAtPriceZero() {
        open(1, 1);
        // A two-sided quote whose bid (the side a seller trades on) is checked at entry; a zero bid
        // cannot get in, so a quote on the right side is the only kind that can be hit.
        quote(1, DEALER, 11, 0L, 100_000L);
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("BidPx is required: the requester sells"));
        windowCloses(1);
        publisher.events().clear();

        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));

        assertThat(publisher.eventsByMethod("TradeExecuted")).isEmpty();
    }

    @Test
    @DisplayName("no quote in time ends the rfq for the requester and every dealer")
    void noQuoteInTimeEndsTheRfqForTheRequesterAndEveryDealer() {
        open(1, 0);
        publisher.events().clear();

        windowCloses(1);

        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement()
                .satisfies(e -> assertThat(e.status()).as("Expired").isEqualTo(7));
        // T-0351: no dealer quoted, so none gets a QuoteResponse (it names a quote): each is told by
        // QuoteStatusReport, the requester's status 7.
        assertThat(publisher.eventsByMethod("DealerNotice")).isEmpty();
        assertThat(publisher.eventsByMethod("DealerRfqEnded")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::status, CapturedEvent::instrumentId)
                .containsExactlyInAnyOrder(Tuple.tuple(DEALER, 7, INSTRUMENT),
                        Tuple.tuple(OTHER_DEALER, 7, INSTRUMENT));
    }

    /// T-0351: when the RFQ trades, a dealer that never quoted is told by QuoteStatusReport 6,
    /// "Done away"; one with a quote by QuoteResponse 5.
    @Test
    @DisplayName("the rfq trades and a dealer without a quote is told by status")
    void theRfqTradesAndADealerWithoutAQuoteIsToldByStatus() {
        open(1, 0);
        quote(1, DEALER, 11, 99_000L, 100_000L);
        windowCloses(1);
        publisher.events().clear();

        engine.onCommand(TestRfqCommand.hitLift(1, REQUESTER, 11));

        assertThat(publisher.eventsByMethod("DealerNotice")).isEmpty();
        assertThat(publisher.eventsByMethod("DealerRfqEnded")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(OTHER_DEALER);
            assertThat(e.status()).as("Removed from Market").isEqualTo(6);
            assertThat(e.text()).isEqualTo("Done away");
        });
    }
}
