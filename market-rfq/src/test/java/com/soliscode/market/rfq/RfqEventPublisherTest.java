/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("a dealer that is away is sent only its execution reports")
    void aDealerThatIsAwayIsSentOnlyItsExecutionReports() {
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
    @DisplayName("should enqueue the invitation with its expiry")
    void shouldEnqueueTheInvitationWithItsExpiry() {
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
    @DisplayName("should enqueue quote status update with correct fields")
    void shouldEnqueueQuoteStatusUpdateWithCorrectFields() {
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
    @DisplayName("should enqueue trade executed with correct fields")
    void shouldEnqueueTradeExecutedWithCorrectFields() {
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
    @DisplayName("should enqueue the rfqs end with a fix quote status")
    void shouldEnqueueTheRfqsEndWithAFixQuoteStatus() {
        publisher.publishRfqEnded(SESSION_ID, RFQ_ID, 7, "Selection timeout");

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(RfqEvent.RFQ_ENDED);
        assertThat(event.status()).as("QuoteStatus 7, Expired").isEqualTo(7);
        assertThat(event.text()).isEqualTo("Selection timeout");
    }

    @Test
    @DisplayName("should enqueue a presented quote with both sides")
    void shouldEnqueueAPresentedQuoteWithBothSides() {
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
    @DisplayName("should enqueue a dealer notice and a request reject")
    void shouldEnqueueADealerNoticeAndARequestReject() {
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
    @DisplayName("should enqueue quote expired with correct fields")
    void shouldEnqueueQuoteExpiredWithCorrectFields() {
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
    @DisplayName("should suppress publish when lease not held")
    void shouldSuppressPublishWhenLeaseNotHeld() {
        LeaseManager neverHeld = new NeverHeldLeaseManager();
        RfqEventPublisher standbyPublisher = new RfqEventPublisher(queue, neverHeld);

        standbyPublisher.publishInvitation(SESSION_ID, RFQ_ID, INSTRUMENT_ID, 0, 1000L, 0L, 1);

        assertThat(queue.poll()).isNull();
    }

    @Test
    @DisplayName("should never drop when many events are published")
    void shouldNeverDropWhenManyEventsArePublished() {
        // ADR 048: the journal has no capacity to run out of (the outbound queue dropped on full).
        for (int i = 0; i < 10_000; i++) {
            publisher.publishInvitation(SESSION_ID, RFQ_ID + i, INSTRUMENT_ID, 0, 100L, 0L, 1);
        }

        assertThat(queue.all()).hasSize(10_000);
    }

    @Test
    @DisplayName("both legs of a trade share one trade id numbered under its command")
    void bothLegsOfATradeShareOneTradeIdNumberedUnderItsCommand() {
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
    @DisplayName("every event names its targets participant")
    void everyEventNamesItsTargetsParticipant() {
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
    @DisplayName("a fills legs carry their accounts and the commands time")
    void aFillsLegsCarryTheirAccountsAndTheCommandsTime() {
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
    @DisplayName("the end of day is journaled with its date")
    void theEndOfDayIsJournaledWithItsDate() {
        publisher.publishEodCut(20_261_104L);

        List<RfqEvent> events = drain();
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo(RfqEvent.EOD_CUT);
            assertThat(e.price()).isEqualTo(20_261_104L);
            assertThat(e.targetSessionId()).isZero();
        });
    }

    // --- ADR 065 (T-0310) ---------------------------------------------------------------------------

    @Test
    @DisplayName("an event names the engine's participant and goes to its live session or to none")
    void anEventNamesTheEnginesParticipantAndGoesToItsLiveSessionOrToNone() {
        publisher.setParticipantOf(p -> p);
        publisher.setTargetOf(p -> p == 3 ? 40 : 0);

        publisher.publishRfqEnded(3, RFQ_ID, 7, "x");
        publisher.publishRfqEnded(4, RFQ_ID, 7, "y");

        assertThat(drain()).extracting(RfqEvent::targetSessionId, RfqEvent::participantId)
                .containsExactly(tuple(40, 3), tuple(0, 4));
    }

    @Test
    @DisplayName("participant and context records are journal only with what they record")
    void participantAndContextRecordsAreJournalOnlyWithWhatTheyRecord() {
        publisher.beginCommand(12L, 5L);
        publisher.publishParticipant(2, "DEALER-A");
        publisher.publishContext(2, RfqEvent.CLIENT_ID_QUOTE_ID, "q-1", 9L, RFQ_ID);

        List<RfqEvent> events = drain();
        assertThat(events.get(0)).satisfies(e -> {
            assertThat(e.eventType()).isEqualTo(RfqEvent.PARTICIPANT);
            assertThat(e.participantId()).isEqualTo(2);
            assertThat(e.text()).isEqualTo("DEALER-A");
            assertThat(e.targetSessionId()).isZero();
        });
        assertThat(events.get(1)).satisfies(e -> {
            assertThat(e.eventType()).isEqualTo(RfqEvent.RFQ_CONTEXT);
            assertThat(e.commandSeqNo()).isEqualTo(12L);
            assertThat(e.venueId()).isEqualTo(9L);
            assertThat(e.clientIdKind()).isEqualTo(RfqEvent.CLIENT_ID_QUOTE_ID);
            assertThat(e.text()).isEqualTo("q-1");
            assertThat(e.rfqId()).isEqualTo(RFQ_ID);
            assertThat(e.quoteId()).isZero();
            assertThat(e.price()).isZero();
        });
    }

    @Test
    @DisplayName("a replay compares each event with the journal's appending none until the journal ends")
    void aReplayComparesEachEventWithTheJournalsAppendingNoneUntilTheJournalEnds() {
        publisher.publishEodCut(1L);
        publisher.publishEodCut(2L);
        int written = queue.all().size();

        publisher.beginReplay(queue.readerAfter(0), RfqEventComparator.FIELDS);
        publisher.publishEodCut(1L);
        assertThat(publisher.replaying()).isTrue();
        publisher.publishEodCut(2L);
        publisher.publishEodCut(3L);
        publisher.endReplay();

        assertThat(publisher.replaying()).isFalse();
        assertThat(publisher.replayCompared()).isEqualTo(2L);
        assertThat(publisher.replayWritten()).isEqualTo(1L);
        assertThat(queue.all()).hasSize(written + 1);
        assertThat(queue.all().get(written).price()).isEqualTo(3L);
    }

    @Test
    @DisplayName("a replay refuses an event that differs and a journal longer than it")
    void aReplayRefusesAnEventThatDiffersAndAJournalLongerThanIt() {
        publisher.publishEodCut(1L);
        publisher.publishEodCut(2L);

        publisher.beginReplay(queue.readerAfter(0), RfqEventComparator.FIELDS);
        publisher.beginCommand(4L, 0L);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> publisher.publishEodCut(9L))
                .isInstanceOf(RfqReplayMismatchException.class).hasMessageContaining("RFQ command 4");

        publisher.beginReplay(queue.readerAfter(0), RfqEventComparator.FIELDS);
        publisher.publishEodCut(1L);
        org.assertj.core.api.Assertions.assertThatThrownBy(publisher::endReplay)
                .isInstanceOf(RfqReplayMismatchException.class).hasMessageContaining("past the replay");
    }

    @Test
    @DisplayName("the field comparator compares every field and the record")
    void theFieldComparatorComparesEveryFieldAndTheRecord() {
        publisher.publishTradeExecuted(SESSION_ID, RFQ_ID, 9L, INSTRUMENT_ID, 0, 100L, 10L, 0L, 1L, 0, 902);
        publisher.publishTradeExecuted(SESSION_ID, RFQ_ID, 9L, INSTRUMENT_ID, 0, 100L, 10L, 0L, 1L, 0, 903);
        publisher.publishTradeExecuted(SESSION_ID, RFQ_ID, 9L, INSTRUMENT_ID, 0, 100L, 10L, 0L, 1L, 0, 902);
        List<RfqEvent> events = drain();

        assertThat(RfqEventComparator.sameFields(events.get(0), events.get(2))).isTrue();
        assertThat(RfqEventComparator.sameFields(events.get(0), events.get(1))).isFalse();
    }
}
