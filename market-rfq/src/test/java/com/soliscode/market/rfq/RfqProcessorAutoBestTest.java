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
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0303 (Feature 011 Rule TE-2): under AUTO_BEST the venue executes against the best quote once
/// quotes are presented; a quote whose ValidUntilTime has passed expires first and is not executed.
@Tag("unit")
class RfqProcessorAutoBestTest {

    private static final long RFQ_ID = 10L;
    private static final int REQUESTER = 1;
    private static final int DEALER_A = 2;
    private static final int DEALER_B = 3;
    private static final int INSTRUMENT_ID = 42;
    private static final long QUANTITY = 1000L;
    private static final long QUOTE_ID_A = 100L;
    private static final long QUOTE_ID_B = 101L;
    private static final long OFFER_A = 10_100L;
    private static final long OFFER_B = 10_200L;
    private static final long VALID_UNTIL = 1_800_000_060_000L;

    private final CapturingRfqEventPublisher publisher = new CapturingRfqEventPublisher();
    private final RfqProcessor processor = new RfqProcessor(8, new QuoteTypeEnforcer(false, 1));
    private final DealerRouter dealerRouter = new DealerRouter(Map.of(), new int[] {DEALER_A, DEALER_B});
    private final QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
    private QuoteWindowManager windowManager;

    @BeforeEach
    void setUp() {
        QuoteWindowStrategy neverClose = mock(QuoteWindowStrategy.class);
        when(neverClose.onRfqOpened(RFQ_ID, INSTRUMENT_ID, 0)).thenReturn(Long.MAX_VALUE);
        windowManager = new QuoteWindowManager(neverClose, mock(RfqTimerCommandPublisher.class), 300);
        processor.configure(false, true, 1);
        processor.open(TestRfqCommand.quoteRequest(RFQ_ID, REQUESTER, INSTRUMENT_ID, 0, QUANTITY), dealerRouter,
            windowManager, publisher);
    }

    private void quote(final int dealer, final long quoteId, final long offer, final long validUntil) {
        TestRfqCommand q = TestRfqCommand.quote(RFQ_ID, dealer, quoteId, offer - 200L, offer, QUANTITY, 1);
        q.expireTimeMs = validUntil;
        assertThat(processor.onQuote(q, windowManager, publisher, false, 1)).isTrue();
    }

    /// ADR 065: the candidate is held for its risk check, here passed at once.
    private void execute(final long nowMs) {
        processor.autoExecuteBest(selector, publisher, nowMs);
        if (processor.selection().pending()) {
            processor.executeHeld(publisher, RfqTradeReporter.none(), 1L);
            processor.selection().release();
        }
    }

    @Test
    @DisplayName("nothing executes before quotes are presented")
    void nothingExecutesBeforeQuotesArePresented() {
        quote(DEALER_A, QUOTE_ID_A, OFFER_A, 0L);
        publisher.events().clear();

        execute(VALID_UNTIL);

        assertThat(publisher.events()).isEmpty();
        assertThat(processor.state()).isEqualTo(RfqSessionState.OPEN);
    }

    @Test
    @DisplayName("without the venues time the best quote executes whatever its valid until time")
    void withoutTheVenuesTimeTheBestQuoteExecutesWhateverItsValidUntilTime() {
        quote(DEALER_A, QUOTE_ID_A, OFFER_A, VALID_UNTIL);
        quote(DEALER_B, QUOTE_ID_B, OFFER_B, 0L);
        processor.closeWindow(publisher);
        publisher.events().clear();

        execute(0L);

        assertThat(processor.state()).isEqualTo(RfqSessionState.EXECUTED);
        assertThat(publisher.eventsByMethod("QuoteExpired")).isEmpty();
        assertThat(publisher.eventsByMethod("TradeExecuted"))
            .extracting(CapturedEvent::targetSessionId).containsExactlyInAnyOrder(REQUESTER, DEALER_A);
        assertThat(publisher.eventsByMethod("TradeExecuted")).allSatisfy(e -> {
            assertThat(e.quoteId()).isEqualTo(QUOTE_ID_A);
            assertThat(e.price()).isEqualTo(OFFER_A);
        });
    }

    @Test
    @DisplayName("a best quote past its valid until time expires and the next executes")
    void aBestQuotePastItsValidUntilTimeExpiresAndTheNextExecutes() {
        quote(DEALER_A, QUOTE_ID_A, OFFER_A, VALID_UNTIL);
        quote(DEALER_B, QUOTE_ID_B, OFFER_B, 0L);
        processor.closeWindow(publisher);
        publisher.events().clear();

        execute(VALID_UNTIL);

        assertThat(publisher.eventsByMethod("QuoteExpired")).extracting(CapturedEvent::quoteId)
            .containsOnly(QUOTE_ID_A);
        assertThat(processor.state()).isEqualTo(RfqSessionState.EXECUTED);
        assertThat(publisher.eventsByMethod("TradeExecuted"))
            .extracting(CapturedEvent::targetSessionId).containsExactlyInAnyOrder(REQUESTER, DEALER_B);
        assertThat(publisher.eventsByMethod("TradeExecuted")).allSatisfy(e -> {
            assertThat(e.quoteId()).isEqualTo(QUOTE_ID_B);
            assertThat(e.price()).isEqualTo(OFFER_B);
        });
    }

    @Test
    @DisplayName("a quote still valid at the venues time executes")
    void aQuoteStillValidAtTheVenuesTimeExecutes() {
        quote(DEALER_A, QUOTE_ID_A, OFFER_A, VALID_UNTIL);
        processor.closeWindow(publisher);
        publisher.events().clear();

        execute(VALID_UNTIL - 1L);

        assertThat(publisher.eventsByMethod("QuoteExpired")).isEmpty();
        assertThat(processor.state()).isEqualTo(RfqSessionState.EXECUTED);
        assertThat(publisher.eventsByMethod("TradeExecuted")).allSatisfy(e -> assertThat(e.price()).isEqualTo(OFFER_A));
    }

    @Test
    @DisplayName("when every quote has expired the rfq ends with no trade")
    void whenEveryQuoteHasExpiredTheRfqEndsWithNoTrade() {
        quote(DEALER_A, QUOTE_ID_A, OFFER_A, VALID_UNTIL);
        processor.closeWindow(publisher);
        publisher.events().clear();

        execute(VALID_UNTIL);

        assertThat(processor.state()).isEqualTo(RfqSessionState.EXPIRED);
        assertThat(publisher.eventsByMethod("TradeExecuted")).isEmpty();
        assertThat(publisher.eventsByMethod("RfqEnded")).anySatisfy(e -> {
            assertThat(e.targetSessionId()).isEqualTo(REQUESTER);
            assertThat(e.status()).as("Expired").isEqualTo(RfqEventPublisher.QS_EXPIRED);
        });
    }
}
