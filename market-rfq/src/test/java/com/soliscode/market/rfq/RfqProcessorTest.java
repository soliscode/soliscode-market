/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqSessionState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("unit")
class RfqProcessorTest {

    private static final long RFQ_ID = 10L;
    private static final int REQUESTER = 1;
    private static final int DEALER_A = 2;
    private static final int DEALER_B = 3;
    private static final int INSTRUMENT_ID = 42;
    private static final long QUANTITY = 1000L;
    private static final long QUOTE_ID_A = 100L;
    private static final long QUOTE_ID_B = 101L;

    private RfqProcessor processor;
    private RfqEngineTestSupport.CapturingRfqEventPublisher publisher;
    private DealerRouter dealerRouter;
    private QuoteWindowManager windowManager;

    @BeforeEach
    void setUp() {
        publisher = new RfqEngineTestSupport.CapturingRfqEventPublisher();
        processor = new RfqProcessor(8, new QuoteTypeEnforcer(false, 1));
        dealerRouter = new DealerRouter(Map.of(), new int[]{DEALER_A, DEALER_B});

        QuoteWindowStrategy neverCloseStrategy = mock(QuoteWindowStrategy.class);
        when(neverCloseStrategy.onRfqOpened(RFQ_ID, INSTRUMENT_ID, 0)).thenReturn(Long.MAX_VALUE);
        when(neverCloseStrategy.onQuoteReceived(RFQ_ID, 1)).thenReturn(false);
        when(neverCloseStrategy.onQuoteReceived(RFQ_ID, 2)).thenReturn(false);

        RfqTimerCommandPublisher timerPub = mock(RfqTimerCommandPublisher.class);
        windowManager = new QuoteWindowManager(neverCloseStrategy, timerPub, 300);

    }

    private void openRfq() {
        RfqEngineTestSupport.TestRfqCommand req =
            RfqEngineTestSupport.TestRfqCommand.quoteRequest(RFQ_ID, REQUESTER, INSTRUMENT_ID, 0, QUANTITY);
        processor.open(req, dealerRouter, windowManager, publisher);
        publisher.events().clear();
    }

    private void addQuote(final int dealerSession, final long quoteId, final long bidPrice, final long askPrice) {
        RfqEngineTestSupport.TestRfqCommand q =
            RfqEngineTestSupport.TestRfqCommand.quote(RFQ_ID, dealerSession, quoteId, bidPrice, askPrice, QUANTITY, 1);
        processor.onQuote(q, windowManager, publisher, false, 1);
    }

    @Test
    @DisplayName("should reject quote when rfq not open")
    void shouldRejectQuoteWhenRfqNotOpen() {
        openRfq();
        processor.closeWindow(publisher);
        publisher.events().clear();

        RfqEngineTestSupport.TestRfqCommand lateQuote =
            RfqEngineTestSupport.TestRfqCommand.quote(RFQ_ID, DEALER_A, QUOTE_ID_A, 9900L, 10100L, QUANTITY, 1);
        processor.onQuote(lateQuote, windowManager, publisher, false, 1);

        // T-0303 (Rule Q-S-1): QuoteStatusReport 297=5, "Quote window has closed".
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(DEALER_A);
            assertThat(e.status()).isEqualTo(5);
            assertThat(e.text()).isEqualTo("Quote window has closed");
        });
    }

    @Test
    @DisplayName("should reject quote when quote type invalid")
    void shouldRejectQuoteWhenQuoteTypeInvalid() {
        // Rebuild processor with strict QuoteType enforcement, then open the RFQ
        processor = new RfqProcessor(8, new QuoteTypeEnforcer(true, 1));
        RfqEngineTestSupport.TestRfqCommand req =
            RfqEngineTestSupport.TestRfqCommand.quoteRequest(RFQ_ID, REQUESTER, INSTRUMENT_ID, 0, QUANTITY);
        processor.open(req, dealerRouter, windowManager, publisher);
        publisher.events().clear();

        // quoteType 0xFF = absent → rejected when requireSpecification=true
        RfqEngineTestSupport.TestRfqCommand q = new RfqEngineTestSupport.TestRfqCommand();
        q.commandType = 2;
        q.sessionId = DEALER_A;
        q.rfqId = RFQ_ID;
        q.quoteId = QUOTE_ID_A;
        q.bidPrice = 9900L;
        q.askPrice = 10100L;
        q.quantity = QUANTITY;
        q.quoteType = 0xFF;

        processor.onQuote(q, windowManager, publisher, false, 1);

        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
            .anyMatch(e -> e.status() == 5);
    }

    // ---- T-0342 (Feature 011 Rule QT-1): the QuoteType the request asks for ----

    private void openRfqAsking(final int requestQuoteType) {
        RfqEngineTestSupport.TestRfqCommand req =
            RfqEngineTestSupport.TestRfqCommand.quoteRequest(RFQ_ID, REQUESTER, INSTRUMENT_ID, 0, QUANTITY);
        req.quoteType = requestQuoteType;
        processor.open(req, dealerRouter, windowManager, publisher);
    }

    private RfqEngineTestSupport.TestRfqCommand quoteOfType(final int dealer, final long quoteId, final int type) {
        return RfqEngineTestSupport.TestRfqCommand.quote(RFQ_ID, dealer, quoteId, 9900L, 10100L, QUANTITY, type);
    }

    @Test
    @DisplayName("a request naming no quote type asks for tradeable quotes and refuses an indicative one")
    void aRequestNamingNoQuoteTypeAsksForTradeableQuotesAndRefusesAnIndicativeOne() {
        openRfqAsking(0xFF);

        assertThat(publisher.eventsByMethod("Invitation")).hasSize(2).allMatch(e -> e.status() == 1);
        assertThat(processor.requestedQuoteType()).isEqualTo(1);
        publisher.events().clear();

        assertThat(processor.onQuote(quoteOfType(DEALER_A, QUOTE_ID_A, 0), windowManager, publisher, false, 0))
            .isFalse();
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(DEALER_A);
            assertThat(e.quoteId()).isEqualTo(QUOTE_ID_A);
            assertThat(e.status()).isEqualTo(5);
            assertThat(e.text()).isEqualTo(RfqProcessor.INDICATIVE_REFUSED);
        });
        assertThat(processor.quoteCollector().getByQuoteId(QUOTE_ID_A)).isNull();

        publisher.events().clear();
        assertThat(processor.onQuote(quoteOfType(DEALER_B, QUOTE_ID_B, 1), windowManager, publisher, false, 0))
            .isTrue();
    }

    @Test
    @DisplayName("a request for tradeable quotes refuses a quote that is indicative by the venues default")
    void aRequestForTradeableQuotesRefusesAQuoteThatIsIndicativeByTheVenuesDefault() {
        processor = new RfqProcessor(8, new QuoteTypeEnforcer(false, 0));
        openRfqAsking(1);
        publisher.events().clear();

        assertThat(processor.onQuote(quoteOfType(DEALER_A, QUOTE_ID_A, 0xFF), windowManager, publisher, false, 0))
            .isFalse();
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo(RfqProcessor.INDICATIVE_REFUSED));
    }

    @Test
    @DisplayName("a request for indicative quotes takes them and shows them as indicative")
    void aRequestForIndicativeQuotesTakesThemAndShowsThemAsIndicative() {
        openRfqAsking(0);

        assertThat(publisher.eventsByMethod("Invitation")).hasSize(2).allMatch(e -> e.status() == 0);
        publisher.events().clear();

        assertThat(processor.onQuote(quoteOfType(DEALER_A, QUOTE_ID_A, 0), windowManager, publisher, false, 0))
            .isTrue();
        assertThat(processor.onQuote(quoteOfType(DEALER_B, QUOTE_ID_B, 1), windowManager, publisher, false, 0))
            .isTrue();
        publisher.events().clear();
        processor.closeWindow(publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        assertThat(publisher.eventsByMethod("QuotePresented"))
            .anySatisfy(e -> {
                assertThat(e.quoteId()).isEqualTo(QUOTE_ID_A);
                assertThat(e.status()).as("QuoteType").isEqualTo(0);
            })
            .anySatisfy(e -> {
                assertThat(e.quoteId()).isEqualTo(QUOTE_ID_B);
                assertThat(e.status()).as("QuoteType").isEqualTo(1);
            });
    }

    @Test
    @DisplayName("the request default applies to a request naming no quote type")
    void theRequestDefaultAppliesToARequestNamingNoQuoteType() {
        processor = new RfqProcessor(8, new QuoteTypeEnforcer(false, 1, 0));
        openRfqAsking(0xFF);

        assertThat(publisher.eventsByMethod("Invitation")).hasSize(2).allMatch(e -> e.status() == 0);
        publisher.events().clear();
        assertThat(processor.onQuote(quoteOfType(DEALER_A, QUOTE_ID_A, 0), windowManager, publisher, false, 0))
            .isTrue();
    }

    @Test
    @DisplayName("reset forgets the requested quote type")
    void resetForgetsTheRequestedQuoteType() {
        openRfqAsking(0);
        processor.reset();
        assertThat(processor.requestedQuoteType()).isEqualTo(1);
    }

    @Test
    @DisplayName("should reject quote when quantity policy mismatch")
    void shouldRejectQuoteWhenQuantityPolicyMismatch() {
        openRfq();
        publisher.events().clear();

        // EXACT policy (0): quote qty differs from requested qty
        RfqEngineTestSupport.TestRfqCommand q =
            RfqEngineTestSupport.TestRfqCommand.quote(RFQ_ID, DEALER_A, QUOTE_ID_A, 9900L, 10100L, QUANTITY + 100, 1);
        processor.onQuote(q, windowManager, publisher, false, 0);

        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
            .anyMatch(e -> e.status() == 5);
    }

    @Test
    @DisplayName("should transition to expired when window closes with no quotes")
    void shouldTransitionToExpiredWhenWindowClosesWithNoQuotes() {
        openRfq();
        publisher.events().clear();

        processor.closeWindow(publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.EXPIRED);
        assertThat(publisher.eventsByMethod("RfqEnded"))
            .anyMatch(e -> e.targetSessionId() == REQUESTER && e.rfqId() == RFQ_ID);
    }

    @Test
    @DisplayName("should transition to quotes presented when window closes with quotes")
    void shouldTransitionToQuotesPresentedWhenWindowClosesWithQuotes() {
        openRfq();
        addQuote(DEALER_A, QUOTE_ID_A, 9900L, 10100L);
        publisher.events().clear();

        processor.closeWindow(publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
    }

    @Test
    @DisplayName("should tell the requester and every dealer when the requester passes")
    void shouldTellTheRequesterAndEveryDealerWhenTheRequesterPasses() {
        openRfq();
        addQuote(DEALER_A, QUOTE_ID_A, 9900L, 10100L);
        addQuote(DEALER_B, QUOTE_ID_B, 9800L, 10200L);
        publisher.events().clear();

        processor.onRequesterPass(publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.CANCELLED);
        // T-0302: the requester QuoteStatus 4 (Canceled All); each dealer QuoteResponse 6 (Pass).
        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement()
            .satisfies(e -> assertThat(e.status()).isEqualTo(4));
        assertThat(publisher.eventsByMethod("DealerNotice"))
            .extracting(RfqEngineTestSupport.CapturedEvent::targetSessionId, RfqEngineTestSupport.CapturedEvent::status)
            .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(DEALER_A, 6),
                org.assertj.core.groups.Tuple.tuple(DEALER_B, 6));
    }

    @Test
    @DisplayName("should expire entire rfq when last quote expires")
    void shouldExpireEntireRfqWhenLastQuoteExpires() {
        openRfq();
        addQuote(DEALER_A, QUOTE_ID_A, 9900L, 10100L);
        processor.closeWindow(publisher);
        publisher.events().clear();

        processor.onQuoteExpired(QUOTE_ID_A, publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.EXPIRED);
        assertThat(publisher.eventsByMethod("RfqEnded"))
            .anyMatch(e -> e.targetSessionId() == REQUESTER);
    }

    @Test
    @DisplayName("should no op on window expired when not open")
    void shouldNoOpOnWindowExpiredWhenNotOpen() {
        openRfq();
        addQuote(DEALER_A, QUOTE_ID_A, 9900L, 10100L);
        processor.closeWindow(publisher);
        publisher.events().clear();

        // State is now QUOTES_PRESENTED — onWindowExpired should be a no-op
        processor.onWindowExpired(publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        assertThat(publisher.events()).isEmpty();
    }

    @Test
    @DisplayName("should expire via selection timeout")
    void shouldExpireViaSelectionTimeout() {
        openRfq();
        addQuote(DEALER_A, QUOTE_ID_A, 9900L, 10100L);
        processor.closeWindow(publisher);
        publisher.events().clear();

        processor.onSelectionTimeout(processor.selectionGeneration(), 0L, publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.EXPIRED);
        assertThat(publisher.eventsByMethod("RfqEnded"))
            .anyMatch(e -> e.targetSessionId() == REQUESTER);
        assertThat(publisher.eventsByMethod("DealerNotice"))
            .anyMatch(e -> e.targetSessionId() == DEALER_A);
    }

    @Test
    @DisplayName("the reply window passing ends the counter and leaves the quote standing")
    void theReplyWindowPassingEndsTheCounterAndLeavesTheQuoteStanding() {
        openRfq();
        addQuote(DEALER_A, QUOTE_ID_A, 9900L, 10100L);
        processor.closeWindow(publisher);
        publisher.events().clear();

        // Enter NEGOTIATING via onCounter
        RfqEngineTestSupport.TestRfqCommand counter = new RfqEngineTestSupport.TestRfqCommand();
        counter.commandType = 4;
        counter.sessionId = REQUESTER;
        counter.rfqId = RFQ_ID;
        counter.quoteId = QUOTE_ID_A;
        counter.bidPrice = 9950L;
        counter.askPrice = 10050L;
        counter.quantity = QUANTITY;
        processor.onCounter(counter, counter.requestRef, publisher, true, 0L);
        assertThat(processor.state()).isEqualTo(RfqSessionState.NEGOTIATING);
        publisher.events().clear();

        // T-0357 (Rule NEG item 6): the counter ends, the quote stands, the RFQ is presented again.
        processor.onNegotiationTimeout(QUOTE_ID_A, 0L, publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        assertThat(publisher.eventsByMethod("RfqEnded")).isEmpty();
        assertThat(publisher.eventsByMethod("CounterStatus"))
            .singleElement().satisfies(e -> {
                assertThat(e.targetSessionId()).isEqualTo(REQUESTER);
                assertThat(e.quoteId()).isEqualTo(QUOTE_ID_A);
                assertThat(e.status()).isZero();
                assertThat(e.text()).isEqualTo("Counter expired: the quote stands");
            });
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
            .anyMatch(e -> e.targetSessionId() == DEALER_A && e.status() == 0
                && e.text().equals("Counter expired: the quote stands"));
    }
}
