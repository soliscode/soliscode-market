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
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0303 (Feature 011 Rule Q-S-4): a dealer declines to quote. Only an invited dealer may, once, on an
/// RFQ that has not ended; its live quote is withdrawn, the requester told when it was shown the quote,
/// and a counter on that quote ends.
@Tag("unit")
class RfqProcessorDealerPassTest {

    private static final long RFQ_ID = 10L;
    private static final int REQUESTER = 1;
    private static final int DEALER_A = 2;
    private static final int DEALER_B = 3;
    private static final int NOT_INVITED = 9;
    private static final int INSTRUMENT_ID = 42;
    private static final long QUANTITY = 1000L;
    private static final long QUOTE_ID_A = 100L;
    private static final long QUOTE_ID_B = 101L;

    private final CapturingRfqEventPublisher publisher = new CapturingRfqEventPublisher();
    private final RfqProcessor processor = new RfqProcessor(8, new QuoteTypeEnforcer(false, 1));
    private final DealerRouter dealerRouter = new DealerRouter(Map.of(), new int[] {DEALER_A, DEALER_B});
    private QuoteWindowManager windowManager;

    @BeforeEach
    void setUp() {
        QuoteWindowStrategy neverClose = mock(QuoteWindowStrategy.class);
        when(neverClose.onRfqOpened(RFQ_ID, INSTRUMENT_ID, 0)).thenReturn(Long.MAX_VALUE);
        windowManager = new QuoteWindowManager(neverClose, mock(RfqTimerCommandPublisher.class), 300);
    }

    private void open(final boolean sealed) {
        processor.configure(sealed, false, 1);
        processor.open(TestRfqCommand.quoteRequest(RFQ_ID, REQUESTER, INSTRUMENT_ID, 0, QUANTITY), dealerRouter,
            windowManager, publisher);
    }

    private void quote(final int dealer, final long quoteId, final long offer) {
        processor.onQuote(TestRfqCommand.quote(RFQ_ID, dealer, quoteId, offer - 200L, offer, QUANTITY, 1),
            windowManager, publisher, false, 1);
    }

    /// The requester counters `quoteId` at a price under its offer.
    private void counter(final long quoteId) {
        TestRfqCommand counter = new TestRfqCommand();
        counter.commandType = 4;
        counter.sessionId = REQUESTER;
        counter.rfqId = RFQ_ID;
        counter.quoteId = quoteId;
        counter.askPrice = 10_050L;
        counter.quantity = QUANTITY;
        processor.onCounter(counter, counter.requestRef, publisher, true, 0L);
        assertThat(processor.state()).isEqualTo(RfqSessionState.NEGOTIATING);
    }

    @Test
    @DisplayName("a dealer not invited is told so and the rfq is unchanged")
    void aDealerNotInvitedIsToldSoAndTheRfqIsUnchanged() {
        open(false);
        publisher.events().clear();

        processor.onDealerPass(NOT_INVITED, publisher);

        assertThat(publisher.events()).singleElement().satisfies(e -> {
            assertThat(e.method()).isEqualTo("QuoteReject");
            assertThat(e.targetSessionId()).isEqualTo(NOT_INVITED);
            assertThat(e.rfqId()).isEqualTo(RFQ_ID);
            assertThat(e.text()).isEqualTo("Not invited to quote on this RFQ");
        });
        assertThat(processor.state()).isEqualTo(RfqSessionState.OPEN);
    }

    @Test
    @DisplayName("a second pass by the same dealer changes nothing")
    void aSecondPassByTheSameDealerChangesNothing() {
        open(false);
        processor.onDealerPass(DEALER_A, publisher);
        publisher.events().clear();

        processor.onDealerPass(DEALER_A, publisher);

        assertThat(publisher.events()).isEmpty();
        assertThat(processor.state()).as("the other dealer may still quote").isEqualTo(RfqSessionState.OPEN);
    }

    @Test
    @DisplayName("a pass on an rfq that has ended changes nothing")
    void aPassOnAnRfqThatHasEndedChangesNothing() {
        open(false);
        quote(DEALER_A, QUOTE_ID_A, 10_100L);
        processor.onRequesterPass(publisher);
        publisher.events().clear();

        processor.onDealerPass(DEALER_A, publisher);

        assertThat(publisher.events()).isEmpty();
        assertThat(processor.state()).isEqualTo(RfqSessionState.CANCELLED);
    }

    @Test
    @DisplayName("under sealed a pass while quoting is open withdraws the quote without telling the requester")
    void underSealedAPassWhileQuotingIsOpenWithdrawsTheQuoteWithoutTellingTheRequester() {
        open(true);
        quote(DEALER_A, QUOTE_ID_A, 10_100L);
        publisher.events().clear();

        processor.onDealerPass(DEALER_A, publisher);

        assertThat(publisher.eventsForSession(REQUESTER)).as("it was never shown the quote").isEmpty();
        assertThat(processor.quoteCollector().liveQuoteOf(DEALER_A)).isNull();
        assertThat(processor.state()).as("dealer B may still quote").isEqualTo(RfqSessionState.OPEN);
    }

    @Test
    @DisplayName("the countered dealer passing ends the counter and its quote and the rfq is presented again")
    void theCounteredDealerPassingEndsTheCounterAndItsQuote() {
        open(false);
        quote(DEALER_A, QUOTE_ID_A, 10_100L);
        quote(DEALER_B, QUOTE_ID_B, 10_200L);
        processor.closeWindow(publisher);
        counter(QUOTE_ID_A);
        publisher.events().clear();

        processor.onDealerPass(DEALER_A, publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.QUOTES_PRESENTED);
        assertThat(processor.counterQuoteId()).as("no counter outstanding").isZero();
        assertThat(publisher.eventsForSession(REQUESTER)).singleElement().satisfies(e -> {
            assertThat(e.method()).isEqualTo("QuoteStatusUpdate");
            assertThat(e.quoteId()).isEqualTo(QUOTE_ID_A);
            assertThat(e.status()).as("Removed from Market").isEqualTo(RfqEventPublisher.QS_REMOVED_FROM_MARKET);
            assertThat(e.text()).isEqualTo("The dealer passed");
        });
        assertThat(publisher.eventsByMethod("RfqEnded")).as("dealer B's quote stands").isEmpty();
    }

    @Test
    @DisplayName("another dealer passing during a counter leaves the rfq negotiating")
    void anotherDealerPassingDuringACounterLeavesTheRfqNegotiating() {
        open(false);
        quote(DEALER_A, QUOTE_ID_A, 10_100L);
        quote(DEALER_B, QUOTE_ID_B, 10_200L);
        processor.closeWindow(publisher);
        counter(QUOTE_ID_A);
        publisher.events().clear();

        processor.onDealerPass(DEALER_B, publisher);

        assertThat(processor.state()).isEqualTo(RfqSessionState.NEGOTIATING);
        assertThat(processor.counterQuoteId()).isEqualTo(QUOTE_ID_A);
        assertThat(publisher.eventsForSession(REQUESTER)).singleElement().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(QUOTE_ID_B);
            assertThat(e.text()).isEqualTo("The dealer passed");
        });
    }
}
