package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.RfqEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

@Tag("unit")
class RfqEventPublisherTest {

    private static final long RFQ_ID = 77L;
    private static final int SESSION_ID = 5;
    private static final int INSTRUMENT_ID = 42;

    private ListRfqEventJournal queue;
    private RfqEventPublisher publisher;

    @BeforeEach
    void setUp() {
        queue = new ListRfqEventJournal();
        publisher = new RfqEventPublisher(queue, new RfqEngineTestSupport.AlwaysHeldLeaseManager());
    }

    private List<RfqEvent> drain() {
        List<RfqEvent> events = new ArrayList<>();
        RfqEvent e;
        while ((e = queue.poll()) != null) {
            events.add(e);
        }
        return events;
    }

    @Test
    void aDealerThatIsAway_isSentOnlyItsExecutionReports() {
        int away = 0x10000001;
        publisher.setAwayDealer(target -> target == away);

        publisher.publishDealerNotice(away, RFQ_ID, 0L, INSTRUMENT_ID, 6, 0L, 0L, "");
        publisher.publishQuoteStatusUpdate(away, RFQ_ID, 1L, 5, "Rejected");
        publisher.publishTradeExecuted(away, RFQ_ID, 1L, INSTRUMENT_ID, 1, 100L, 10L);
        publisher.publishWithdrawalsDone(away);
        publisher.publishDealerNotice(SESSION_ID, RFQ_ID, 0L, INSTRUMENT_ID, 6, 0L, 0L, "");

        assertThat(drain()).extracting(RfqEvent::eventType, RfqEvent::targetSessionId).containsExactly(
                tuple(RfqEvent.TRADE_EXECUTED, away),
                tuple(RfqEvent.WITHDRAWALS_DONE, away),
                tuple(RfqEvent.DEALER_NOTICE, SESSION_ID));
    }

    @Test
    void should_enqueueTheInvitation_withItsExpiry() {
        publisher.publishInvitation(SESSION_ID, RFQ_ID, INSTRUMENT_ID, 0, 1000L, 123_456L, 1);

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(RfqEvent.INVITATION);
        assertThat(event.expireTimeMs()).isEqualTo(123_456L);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
        assertThat(event.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(event.side()).isEqualTo(0);
        assertThat(event.quantity()).isEqualTo(1000L);
        assertThat(event.targetSessionId()).isEqualTo(SESSION_ID);
        assertThat(event.quoteType()).as("T-0342: the requested QuoteType").isEqualTo(1);
    }

    @Test
    void should_enqueueQuoteStatusUpdate_withCorrectFields() {
        long quoteId = 200L;
        publisher.publishQuoteStatusUpdate(SESSION_ID, RFQ_ID, quoteId, 5, "Rejected");

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(RfqEvent.QUOTE_STATUS);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
        assertThat(event.quoteId()).isEqualTo(quoteId);
        assertThat(event.status()).isEqualTo(5);
        assertThat(event.text()).isEqualTo("Rejected");
        assertThat(event.targetSessionId()).isEqualTo(SESSION_ID);
    }

    @Test
    void should_enqueueTradeExecuted_withCorrectFields() {
        publisher.publishTradeExecuted(SESSION_ID, RFQ_ID, 9L, INSTRUMENT_ID, 1, 10050L, 500L);

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(RfqEvent.TRADE_EXECUTED);
        assertThat(event.quoteId()).isEqualTo(9L);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
        assertThat(event.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(event.side()).isEqualTo(1);
        assertThat(event.price()).isEqualTo(10050L);
        assertThat(event.quantity()).isEqualTo(500L);
    }

    @Test
    void should_enqueueTheRfqsEnd_withAFixQuoteStatus() {
        publisher.publishRfqEnded(SESSION_ID, RFQ_ID, 7, "Selection timeout");

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(RfqEvent.RFQ_ENDED);
        assertThat(event.status()).as("QuoteStatus 7, Expired").isEqualTo(7);
        assertThat(event.text()).isEqualTo("Selection timeout");
    }

    @Test
    void should_enqueueAPresentedQuote_withBothSides() {
        publisher.publishQuotePresented(SESSION_ID, RFQ_ID, 11L, INSTRUMENT_ID, 99L, 101L, 50L, 1, 777L);

        RfqEvent event = drain().get(0);
        assertThat(event.eventType()).isEqualTo(RfqEvent.QUOTE_PRESENTED);
        assertThat(event.price()).isEqualTo(99L);
        assertThat(event.offerPrice()).isEqualTo(101L);
        assertThat(event.bidSize()).isEqualTo(50L);
        assertThat(event.offerSize()).isEqualTo(50L);
        assertThat(event.quoteType()).isEqualTo(1);
        assertThat(event.expireTimeMs()).isEqualTo(777L);
    }

    @Test
    void should_enqueueADealerNotice_andARequestReject() {
        publisher.publishDealerNotice(SESSION_ID, RFQ_ID, 11L, INSTRUMENT_ID, 2, 99L, 101L, "");
        publisher.publishRequestRejected(SESSION_ID, RFQ_ID, INSTRUMENT_ID, 8, "No eligible dealers");

        List<RfqEvent> events = drain();
        assertThat(events.get(0).eventType()).isEqualTo(RfqEvent.DEALER_NOTICE);
        assertThat(events.get(0).status()).as("QuoteRespType: counter").isEqualTo(2);
        assertThat(events.get(0).offerPrice()).isEqualTo(101L);
        assertThat(events.get(1).eventType()).isEqualTo(RfqEvent.REQUEST_REJECTED);
        assertThat(events.get(1).status()).as("QuoteRequestRejectReason").isEqualTo(8);
    }

    @Test
    void should_enqueueQuoteExpired_withCorrectFields() {
        long quoteId = 300L;
        publisher.publishQuoteExpired(SESSION_ID, RFQ_ID, quoteId);

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(RfqEvent.QUOTE_EXPIRED);
        assertThat(event.status()).isEqualTo(7);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
        assertThat(event.quoteId()).isEqualTo(quoteId);
    }

    @Test
    void should_suppressPublish_whenLeaseNotHeld() {
        LeaseManager neverHeld = new NeverHeldLeaseManager();
        RfqEventPublisher standbyPublisher = new RfqEventPublisher(queue, neverHeld);

        standbyPublisher.publishInvitation(SESSION_ID, RFQ_ID, INSTRUMENT_ID, 0, 1000L, 0L, 1);

        assertThat(queue.poll()).isNull();
    }

    @Test
    void should_neverDrop_whenManyEventsArePublished() {
        // ADR 048: the journal has no capacity to run out of (the outbound queue dropped on full).
        for (int i = 0; i < 10_000; i++) {
            publisher.publishInvitation(SESSION_ID, RFQ_ID + i, INSTRUMENT_ID, 0, 100L, 0L, 1);
        }

        assertThat(queue.all()).hasSize(10_000);
    }

    @Test
    void bothLegsOfATrade_shareOneTradeId_numberedUnderItsCommand() {
        publisher.beginCommand(3L);
        long first = publisher.nextTradeId();
        publisher.publishTradeExecuted(SESSION_ID, RFQ_ID, 9L, INSTRUMENT_ID, 0, 100L, 10L, 0L, first, 0);
        publisher.publishTradeExecuted(0x10000001, RFQ_ID, 9L, INSTRUMENT_ID, 1, 100L, 10L, 0L, first, 0);
        long second = publisher.nextTradeId();
        publisher.beginCommand(4L);
        long next = publisher.nextTradeId();

        List<RfqEvent> events = drain();
        assertThat(events).extracting(RfqEvent::tradeId).containsExactly(first, first);
        assertThat(first).isEqualTo((15L << 59) | (3L << 20) | 1);
        assertThat(second).isEqualTo((15L << 59) | (3L << 20) | 2);
        assertThat(next).isEqualTo((15L << 59) | (4L << 20) | 1);
        assertThat(first).isPositive();
    }

    @Test
    void everyEvent_namesItsTargetsParticipant() {
        publisher.setParticipantOf(target -> target == SESSION_ID ? 31 : 0);

        publisher.publishRequestAccepted(SESSION_ID, RFQ_ID, INSTRUMENT_ID, 0L);
        publisher.publishInvitation(0x10000001, RFQ_ID, INSTRUMENT_ID, 0, 100L, 0L, 1);
        publisher.publishRestartEnded(44, RFQ_ID, INSTRUMENT_ID, true, "Venue restarted");

        assertThat(drain()).extracting(RfqEvent::participantId).containsExactly(31, 0, 44);
    }

    static final class NeverHeldLeaseManager implements LeaseManager {
        @Override public long tryAcquire() { return -1L; }
        @Override public void heartbeat(final long fencingToken) {}
        @Override public void release(final long fencingToken) {}
        @Override public boolean isHeld() { return false; }
        @Override public long currentFencingToken() { return -1L; }
    }

    /// T-0307 (ADR 049): each leg carries its own account and the venue time of the command that
    /// executed.
    @Test
    void aFillsLegs_carryTheirAccounts_andTheCommandsTime() {
        publisher.beginCommand(3L, 1_700_000_000_123L);
        long trade = publisher.nextTradeId();
        publisher.publishTradeExecuted(SESSION_ID, RFQ_ID, 9L, INSTRUMENT_ID, 0, 100L, 10L, 0L, trade, 21);
        publisher.publishTradeExecuted(0x10000001, RFQ_ID, 9L, INSTRUMENT_ID, 1, 100L, 10L, 0L, trade, 22);

        List<RfqEvent> events = drain();
        assertThat(events).extracting(RfqEvent::accountId).containsExactly(21, 22);
        assertThat(events).extracting(RfqEvent::transactTimeMs)
                .containsExactly(1_700_000_000_123L, 1_700_000_000_123L);
        assertThat(RfqEventPublisher.executedBy(trade)).isEqualTo(3L);
    }

    /// T-0307 (ADR 049): the end of a business date is journaled, its date in the price, for no one.
    @Test
    void theEndOfDay_isJournaled_withItsDate() {
        publisher.publishEodCut(20_261_104L);

        List<RfqEvent> events = drain();
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo(RfqEvent.EOD_CUT);
            assertThat(e.price()).isEqualTo(20_261_104L);
            assertThat(e.targetSessionId()).isZero();
        });
    }
}
