/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// ADR 048 (T-0306): the session layer's side of RFQ across a restart. The RFQ context log brings
/// back the clients' ids and continues the venue's; the response poller reads the RFQ event journal
/// from its reported position, never past a report still pending, derives each report's ExecID from
/// its position, and at start-up sends what the last run journaled but did not send to the
/// participant's session, found by participant id.
@Tag("unit")
class RfqRestartSessionTest {

    private static final int REQUESTER_PARTICIPANT = 11;
    private static final int DEALER_PARTICIPANT = 21;

    @TempDir
    Path dir;

    private record Ev(int eventType, int targetSessionId, int status, long rfqId, long quoteId, int side,
                      int participantId, long tradeId, String text) implements RfqEvent {
        @Override public int instrumentId() { return 1; }
        @Override public long price() { return 100_000_000_000L; }
        @Override public long quantity() { return 50L; }
    }

    private static Session session(final String remoteCompId) {
        Session s = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn(remoteCompId);
        when(s.compositeKey()).thenReturn(key);
        when(s.trySend(any(Encoder.class))).thenReturn(100L);
        return s;
    }

    private static String sent(final Session s) {
        ArgumentCaptor<Encoder> captor = ArgumentCaptor.forClass(Encoder.class);
        verify(s, org.mockito.Mockito.atLeastOnce()).trySend(captor.capture());
        Encoder last = captor.getAllValues().get(captor.getAllValues().size() - 1);
        return "|" + ArtioOutboundTestSupport.encode(last).toString().replace('\u0001', '|');
    }

    @Test
    @DisplayName("the context log brings back the clients ids and the venues ids continue")
    void theContextLogBringsBackTheClientsIdsAndTheVenuesIdsContinue() {
        RfqIds before = new RfqIds(16);
        try (RfqContextLog log = new RfqContextLog(dir.resolve("context"))) {
            before.setContextLog(log);
            long rfqId = before.openRfq(3, "MY-QR", 1, 0, "REQ1");
            before.newQuote("DLR1", 5, "DLR-Q1", rfqId);
            before.registerResponse("HIT-1");
        }

        RfqIds after = new RfqIds(16);
        try (RfqContextLog log = new RfqContextLog(dir.resolve("context"))) {
            log.replayInto(after);
        }

        RfqIds.Rfq rfq = after.rfq(1L);
        assertThat(rfq).isNotNull();
        assertThat(rfq.quoteReqId()).isEqualTo("MY-QR");
        assertThat(rfq.requesterCompId()).isEqualTo("REQ1");
        // No session of this run is the requester; its participant is.
        assertThat(rfq.requesterSessionId()).isZero();
        assertThat(rfq.isRequester(3, 0)).isFalse();
        assertThat(rfq.isRequester(0, rfq.requesterParticipantId())).isTrue();
        assertThat(after.requesterRfq(3, "MY-QR")).isNull();
        assertThat(after.dealerQuote("DLR1", "DLR-Q1")).isNotNull();
        assertThat(after.response(1L)).isEqualTo("HIT-1");
        // The venue's ids continue: none is used twice.
        assertThat(after.openRfq(4, "NEXT", 1, 0, "REQ1")).isEqualTo(2L);
        assertThat(after.newQuote("DLR1", 6, "DLR-Q2", 2L)).isEqualTo(2L);
        assertThat(after.registerResponse("HIT-2")).isEqualTo(2L);
        // A dealer's QuoteID stays its own across the restart (T-0353).
        assertThat(after.newQuote("DLR1", 6, "DLR-Q1", 2L)).isEqualTo(-1L);
    }

    @Test
    @DisplayName("the reported position never passes a report still pending and moves on once it is sent")
    void theReportedPositionNeverPassesAReportStillPendingAndMovesOnOnceItIsSent() {
        QueueRfqEventReader journal = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(16);
        long rfqId = ids.openRfq(42, "MY-QR", 1, 0, "REQ1");
        Session requester = session("REQ1");
        Map<Integer, Session> sessions = new HashMap<>();
        sessions.put(42, requester);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        List<Long> reported = new ArrayList<>();
        poller.setReportedSink(reported::add);
        Map<String, Session> live = new HashMap<>();
        poller.setOfflineRoute(compId -> null, live::get, dealerId -> null);
        poller.offlineRetryInterval(0L);

        journal.offer(new Ev(RfqEvent.REQUEST_ACCEPTED, 42, 0, rfqId, 0, 0, 0, 0, ""));
        journal.offer(new Ev(RfqEvent.TRADE_EXECUTED, 7, 0, rfqId, 5, 1, DEALER_PARTICIPANT, 9L, ""));
        journal.offer(new Ev(RfqEvent.RFQ_ENDED, 42, 6, rfqId, 0, 0, 0, 0, "x"));
        poller.drainAll();

        // The dealer's fill (position 2) waits for a session: reported stays at 1.
        assertThat(poller.reported()).isEqualTo(1L);
        assertThat(reported).containsExactly(1L);

        Session dealer = session("DLR1");
        when(dealer.isActive()).thenReturn(true);
        ids.newQuote("DLR1", 7, "DLR-Q", rfqId);
        live.put("DLR1", dealer);
        poller.setOfflineRoute(compId -> null, live::get, dealerId -> "DLR1");
        assertThat(poller.retryPending()).isTrue();
        poller.drainAll();

        verify(dealer, times(1)).trySend(any(Encoder.class));
        assertThat(sent(dealer)).contains("|17=" + (ArtioRfqResponsePoller.RFQ_EXEC_ID_STREAM | 2L) + "|",
                "|527=9|");
        // Sent: the reported position moves to the last event read, not back to the pending one's.
        assertThat(poller.reported()).isEqualTo(3L);
        assertThat(reported).last().isEqualTo(3L);
    }

    /// A Chronicle index jumps at each daily roll (`cycle << 32 | n`): the position kept while a report
    /// waits is the event read before it, never a computed one that no event has.
    @Test
    @DisplayName("while a report at a daily roll waits the reported position is the event read before it")
    void whileAReportAtADailyRollWaitsTheReportedPositionIsTheEventReadBeforeIt() {
        QueueRfqEventReader journal = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(16);
        long rfqId = ids.openRfq(42, "MY-QR", 1, 0, "REQ1");
        Map<Integer, Session> sessions = new HashMap<>();
        sessions.put(42, session("REQ1"));
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        poller.setOfflineRoute(compId -> null, compId -> null, dealerId -> null);
        long dayOne = (20_000L << 32) | 7L;
        long dayTwo = 20_001L << 32;

        journal.offerAt(new Ev(RfqEvent.REQUEST_ACCEPTED, 42, 0, rfqId, 0, 0, 0, 0, ""), dayOne);
        journal.offerAt(new Ev(RfqEvent.TRADE_EXECUTED, 7, 0, rfqId, 5, 1, DEALER_PARTICIPANT, 9L, ""), dayTwo);
        journal.offerAt(new Ev(RfqEvent.RFQ_ENDED, 42, 6, rfqId, 0, 0, 0, 0, "x"), dayTwo + 1);
        poller.drainAll();

        assertThat(poller.reported()).isEqualTo(dayOne);
    }

    @Test
    @DisplayName("an execution reports exec id is its journal position and the trade id is secondary exec id")
    void anExecutionReportsExecIdIsItsJournalPositionAndTheTradeIdIsSecondaryExecId() {
        QueueRfqEventReader journal = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(16);
        long rfqId = ids.openRfq(42, "MY-QR", 1, 0, "REQ1");
        Session requester = session("REQ1");
        Map<Integer, Session> sessions = new HashMap<>();
        sessions.put(42, requester);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        long tradeId = (15L << 59) | (7L << 20) | 1;

        journal.offer(new Ev(RfqEvent.REQUEST_ACCEPTED, 42, 0, rfqId, 0, 0, 0, 0, ""));
        journal.offer(new Ev(RfqEvent.TRADE_EXECUTED, 42, 0, rfqId, 5, 0, REQUESTER_PARTICIPANT, tradeId, ""));
        poller.drainAll();

        assertThat(sent(requester)).contains("|35=8|", "|37=R" + rfqId + "-1|",
                "|17=" + (ArtioRfqResponsePoller.RFQ_EXEC_ID_STREAM | 2L) + "|", "|527=" + tradeId + "|");
    }

    @Test
    @DisplayName("at start up what the last run journaled is sent to each participants session by participant id")
    void atStartUpWhatTheLastRunJournaledIsSentToEachParticipantsSessionByParticipantId() {
        QueueRfqEventReader journal = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(16);
        ids.setParticipantIds(compId -> compId.equals("REQ1") ? REQUESTER_PARTICIPANT : DEALER_PARTICIPANT,
                id -> id == REQUESTER_PARTICIPANT ? "REQ1" : id == DEALER_PARTICIPANT ? "DLR1" : null);
        ids.restoreRfq(new RfqIds.Rfq(4L, 0, "MY-QR", 1, 0, "REQ1", REQUESTER_PARTICIPANT));
        Session requesterAway = session("REQ1");
        Session dealerAway = session("DLR1");
        Map<String, Session> held = Map.of("REQ1", requesterAway, "DLR1", dealerAway);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        poller.setOfflineRoute(held::get, compId -> null, dealerId -> null);
        List<Long> reported = new ArrayList<>();
        poller.setReportedSink(reported::add);

        // The last run's session 3 is gone; the restart's notices name no session at all.
        journal.offer(new Ev(RfqEvent.ENDED_RECORD, 0, 0, 4L, 0, 0, REQUESTER_PARTICIPANT, 0, "Venue restarted"));
        journal.offer(new Ev(RfqEvent.STATUS_REPORT, 3, 0, 4L, 0, 0, REQUESTER_PARTICIPANT, 0, ""));
        journal.offer(new Ev(RfqEvent.RFQ_ENDED, 0, 6, 4L, 0, 0, REQUESTER_PARTICIPANT, 0, "Venue restarted"));
        journal.offer(new Ev(RfqEvent.RFQ_ENDED, 0, 6, 4L, 0, 1, DEALER_PARTICIPANT, 0, "Venue restarted"));
        int sentCount = poller.catchUp();

        assertThat(sentCount).isEqualTo(2);
        assertThat(sent(requesterAway)).contains("|35=AI|", "|131=MY-QR|", "|117=R4|", "|297=6|",
                "|58=Venue restarted|");
        assertThat(sent(dealerAway)).contains("|35=AI|", "|131=R4|", "|297=6|");
        verify(requesterAway, times(1)).trySend(any(Encoder.class));
        assertThat(reported).last().isEqualTo(4L);
    }

    @Test
    @DisplayName("the journals records are never sent while the venue runs")
    void theJournalsRecordsAreNeverSentWhileTheVenueRuns() {
        QueueRfqEventReader journal = new QueueRfqEventReader();
        Session s = session("REQ1");
        Map<Integer, Session> sessions = new HashMap<>();
        sessions.put(42, s);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(new RfqIds(4));

        journal.offer(new Ev(RfqEvent.ENDED_RECORD, 42, 0, 1L, 0, 0, REQUESTER_PARTICIPANT, 0, "x"));
        poller.drainAll();

        verify(s, never()).trySend(any(Encoder.class));
        assertThat(poller.reported()).isEqualTo(1L);
    }
}
