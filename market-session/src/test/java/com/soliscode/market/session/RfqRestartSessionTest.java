/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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

/// ADR 048 (T-0306), ADR 065 (T-0310): the session layer's side of RFQ across a restart. The journal's
/// context records bring back the clients' ids; the response poller reads the RFQ event journal
/// from its reported position, never past a report still pending, derives each report's ExecID from
/// its position, and at start-up sends what the last run journaled but did not send to the
/// participant's session, found by participant id.
@Tag("unit")
class RfqRestartSessionTest {

    private static final int REQUESTER_PARTICIPANT = 11;
    private static final int DEALER_PARTICIPANT = 21;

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

    /// ADR 065 (T-0310, section 4): the poller's start reads the journal from its first record for the
    /// participants and the clients' ids, delivering nothing and answering no risk check yet; then it delivers from
    /// its reported position, so an event after it finds the client's id however long before its context is.
    /// T-0614 (ADR 066, section 9): a check that no `RISK_RESOLVED` follows is answered once the catch-up is done,
    /// wherever it is against the reported position.
    @Test
    @DisplayName("the start takes in the context from the journal's first record, then delivers from reported")
    void theStartTakesInTheContextThenDeliversFromReported() {
        QueueRfqEventReader fromStart = new QueueRfqEventReader();
        fromStart.offer(TestRfqEvent.participant(REQUESTER_PARTICIPANT, "REQ1"));
        fromStart.offer(TestRfqEvent.participant(DEALER_PARTICIPANT, "DLR1"));
        fromStart.offer(TestRfqEvent.request(REQUESTER_PARTICIPANT, "MY-QR", 4L));
        fromStart.offer(TestRfqEvent.of(RfqEvent.INVITATION).target(5).participant(DEALER_PARTICIPANT).rfq(4L));
        fromStart.offer(TestRfqEvent.quote(DEALER_PARTICIPANT, "DLR-Q", 1L, 4L));
        fromStart.offer(TestRfqEvent.of(RfqEvent.RISK_CHECK).check(9L).rfq(4L).participant(REQUESTER_PARTICIPANT));
        QueueRfqEventReader fromReported = new QueueRfqEventReader();
        Session requesterAway = session("REQ1");
        Session dealerAway = session("DLR1");
        Map<String, Session> held = Map.of("REQ1", requesterAway, "DLR1", dealerAway);
        RfqIds ids = new RfqIds(16);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(fromReported, new HashMap<>(),
                new SessionRegistry(), new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        poller.setOfflineRoute(held::get, compId -> null);
        BoundedRfqTransport engine = new BoundedRfqTransport(10);
        poller.setRiskAnswers(new RfqRiskAnswers(new RfqPreTradeRisk(new KillSwitchRegistry(),
                mock(com.soliscode.market.api.MembershipService.class), null, new PositionStore(),
                new DailyVolumeStore(), new RfqTradesInFlight()), new RfqCommandOutbox(engine), ids, compId -> -1));

        assertThat(poller.takeInContext(fromStart)).isEqualTo(6L);
        verify(requesterAway, never()).trySend(any(Encoder.class));
        verify(dealerAway, never()).trySend(any(Encoder.class));
        assertThat(engine.taken()).as("no risk check answered").isEmpty();
        assertThat(ids.compIdOf(DEALER_PARTICIPANT)).isEqualTo("DLR1");

        // After the reported position: the restart's notices, by participant number alone.
        fromReported.offerAt(new Ev(RfqEvent.RFQ_ENDED, 0, 6, 4L, 0, 0, REQUESTER_PARTICIPANT, 0,
                "Venue restarted"), 7L);
        fromReported.offer(new Ev(RfqEvent.QUOTE_STATUS, 0, 6, 4L, 1L, 1, DEALER_PARTICIPANT, 0, "Venue restarted"));
        assertThat(poller.catchUp()).isEqualTo(2);

        assertThat(sent(requesterAway)).contains("|35=AI|", "|131=MY-QR|", "|117=R4|", "|297=6|");
        assertThat(sent(dealerAway)).contains("|35=AI|", "|131=R4|", "|117=DLR-Q|", "|297=6|");
        // T-0614 (ADR 066, section 9): a check the journal holds unresolved is answered at the catch-up's end,
        // though it came before the reported position.
        assertThat(engine.taken()).as("the start's unresolved check, answered once the catch-up is done")
                .extracting(com.soliscode.market.api.RfqCommand::checkId).containsExactly(9L);
    }

    /// T-0617 (ADR 067, section 2): on RFQ's cluster the start is one pass over one reader from the first record:
    /// the records up to the reported position are taken in (the context, the totals, the risk checks), nothing of
    /// them delivered; the pass stops at the first record past it, which the catch-up delivers first, with those
    /// after it; no record is delivered twice, and the reported position moves on from the record numbers.
    @Test
    @DisplayName("the start is one pass split at the reported position: context up to it, delivery after it")
    void theStartIsOnePassSplitAtTheReportedPosition() {
        QueueRfqEventReader output = new QueueRfqEventReader();
        output.offer(TestRfqEvent.participant(REQUESTER_PARTICIPANT, "REQ1"));
        output.offer(TestRfqEvent.participant(DEALER_PARTICIPANT, "DLR1"));
        output.offer(TestRfqEvent.request(REQUESTER_PARTICIPANT, "MY-QR", 4L));
        output.offer(TestRfqEvent.of(RfqEvent.TRADE_EXECUTED).account(7).instrument(3).side(0).quantity(30L)
                .trade(1L).participant(REQUESTER_PARTICIPANT).rfq(4L));
        output.offer(TestRfqEvent.of(RfqEvent.RISK_CHECK).check(9L).rfq(4L).participant(REQUESTER_PARTICIPANT));
        output.offer(TestRfqEvent.quote(DEALER_PARTICIPANT, "DLR-Q", 1L, 4L));
        output.offer(new Ev(RfqEvent.RFQ_ENDED, 0, 6, 4L, 0, 0, REQUESTER_PARTICIPANT, 0, "Venue restarted"));
        output.offer(new Ev(RfqEvent.QUOTE_STATUS, 0, 6, 4L, 1L, 1, DEALER_PARTICIPANT, 0, "Venue restarted"));
        Session requesterAway = session("REQ1");
        Session dealerAway = session("DLR1");
        Map<String, Session> held = Map.of("REQ1", requesterAway, "DLR1", dealerAway);
        RfqIds ids = new RfqIds(16);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(output, new HashMap<>(),
                new SessionRegistry(), new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        poller.setOfflineRoute(held::get, compId -> null);
        BoundedRfqTransport engine = new BoundedRfqTransport(10);
        poller.setRiskAnswers(new RfqRiskAnswers(new RfqPreTradeRisk(new KillSwitchRegistry(),
                mock(com.soliscode.market.api.MembershipService.class), null, new PositionStore(),
                new DailyVolumeStore(), new RfqTradesInFlight()), new RfqCommandOutbox(engine), ids, compId -> -1));
        PositionStore positions = new PositionStore();
        poller.setTotalsRebuild(new RfqTotalsRebuild(
                new PositionFillHandler(positions, new DailyVolumeStore(), new OrderContextStore()), 6L));
        List<Long> told = new ArrayList<>();
        poller.addTradeListener(new RfqTradeListener() {
            @Override
            public void onJournaled(final RfqEvent event, final long position) {
                told.add(position);
            }
        });
        List<Long> reported = new ArrayList<>();
        poller.setReportedSink(reported::add);

        assertThat(poller.takeInContextUpTo(6L)).as("the records up to the reported position").isEqualTo(6L);
        verify(requesterAway, never()).trySend(any(Encoder.class));
        verify(dealerAway, never()).trySend(any(Encoder.class));
        assertThat(engine.taken()).as("no risk check answered yet").isEmpty();
        assertThat(positions.getOrCreate(7, 3).longQty()).as("the leg before it, counted at the start")
                .isEqualTo(30L);
        assertThat(poller.reported()).isEqualTo(6L);

        assertThat(poller.catchUp()).as("the record past it, and the one after").isEqualTo(2);
        assertThat(output.isEmpty()).isTrue();

        verify(requesterAway, times(1)).trySend(any(Encoder.class));
        verify(dealerAway, times(1)).trySend(any(Encoder.class));
        assertThat(sent(requesterAway)).contains("|35=AI|", "|131=MY-QR|", "|297=6|");
        assertThat(sent(dealerAway)).contains("|35=AI|", "|117=DLR-Q|");
        assertThat(told).as("nothing up to the reported position told downstream again").isEmpty();
        assertThat(engine.taken()).extracting(com.soliscode.market.api.RfqCommand::checkId).containsExactly(9L);
        assertThat(reported).containsExactly(7L, 8L);
        poller.drainAll();
        verify(requesterAway, times(1)).trySend(any(Encoder.class));
    }

    /// T-0617 (ADR 067, section 2): a reported position at or past the output's end takes every record in and
    /// delivers none.
    @Test
    @DisplayName("a reported position at the output's end delivers nothing")
    void aReportedPositionAtTheOutputsEndDeliversNothing() {
        QueueRfqEventReader output = new QueueRfqEventReader();
        output.offer(TestRfqEvent.participant(REQUESTER_PARTICIPANT, "REQ1"));
        output.offer(new Ev(RfqEvent.RFQ_ENDED, 0, 6, 4L, 0, 0, REQUESTER_PARTICIPANT, 0, "Venue restarted"));
        Session requesterAway = session("REQ1");
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(output, new HashMap<>(),
                new SessionRegistry(), new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(new RfqIds(16));
        poller.setOfflineRoute(Map.of("REQ1", requesterAway)::get, compId -> null);

        assertThat(poller.takeInContextUpTo(2L)).isEqualTo(2L);
        assertThat(poller.catchUp()).isZero();

        verify(requesterAway, never()).trySend(any(Encoder.class));
        assertThat(poller.reported()).isEqualTo(2L);
    }

    /// T-0617 (ADR 067, section 2, as built): a new gateway's start ([Long#MAX_VALUE]) takes in the whole output as it
    /// finds it, delivers none of it, and reports its last record, as `master`'s copy reported from its end.
    @Test
    @DisplayName("a new gateway takes in the whole output, delivers none of it and reports its last record")
    void aNewGatewayTakesInTheWholeOutput() {
        QueueRfqEventReader output = new QueueRfqEventReader();
        output.offer(TestRfqEvent.participant(REQUESTER_PARTICIPANT, "REQ1"));
        output.offer(new Ev(RfqEvent.RFQ_ENDED, 0, 6, 4L, 0, 0, REQUESTER_PARTICIPANT, 0, "Venue restarted"));
        Session requesterAway = session("REQ1");
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(output, new HashMap<>(),
                new SessionRegistry(), new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(new RfqIds(16));
        poller.setOfflineRoute(Map.of("REQ1", requesterAway)::get, compId -> null);
        List<Long> reported = new ArrayList<>();
        poller.setReportedSink(reported::add);

        assertThat(poller.takeInContextUpTo(Long.MAX_VALUE)).isEqualTo(2L);
        assertThat(poller.catchUp()).isZero();

        verify(requesterAway, never()).trySend(any(Encoder.class));
        assertThat(poller.reported()).isEqualTo(2L);
        assertThat(reported).as("the output's end, kept").containsExactly(2L);
    }

    /// T-0614 (ADR 066, section 5): with several gateways, a gateway delivers only to its own participants, while it
    /// still takes in every record (the participants, the clients' ids).
    @Test
    @DisplayName("a gateway delivers only to the participants reference data assigns to it")
    void aGatewayDeliversOnlyToItsOwnParticipants() {
        QueueRfqEventReader fromStart = new QueueRfqEventReader();
        fromStart.offer(TestRfqEvent.participant(REQUESTER_PARTICIPANT, "REQ1"));
        fromStart.offer(TestRfqEvent.participant(DEALER_PARTICIPANT, "DLR1"));
        fromStart.offer(TestRfqEvent.request(REQUESTER_PARTICIPANT, "MY-QR", 4L));
        fromStart.offer(TestRfqEvent.quote(DEALER_PARTICIPANT, "DLR-Q", 1L, 4L));
        QueueRfqEventReader fromReported = new QueueRfqEventReader();
        Session requesterAway = session("REQ1");
        Session dealerAway = session("DLR1");
        Map<String, Session> held = Map.of("REQ1", requesterAway, "DLR1", dealerAway);
        RfqIds ids = new RfqIds(16);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(fromReported, new HashMap<>(),
                new SessionRegistry(), new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        poller.setOfflineRoute(held::get, compId -> null);
        poller.setOwnCompIds("REQ1"::equals);
        poller.takeInContext(fromStart);

        fromReported.offerAt(new Ev(RfqEvent.RFQ_ENDED, 0, 6, 4L, 0, 0, REQUESTER_PARTICIPANT, 0,
                "Venue restarted"), 7L);
        fromReported.offer(new Ev(RfqEvent.QUOTE_STATUS, 0, 6, 4L, 1L, 1, DEALER_PARTICIPANT, 0, "Venue restarted"));
        poller.catchUp();

        assertThat(sent(requesterAway)).contains("|35=AI|", "|131=MY-QR|");
        verify(dealerAway, never()).trySend(any(Encoder.class));
        assertThat(ids.compIdOf(DEALER_PARTICIPANT)).as("another gateway's participant is still known")
                .isEqualTo("DLR1");
    }

    /// T-0617 (ADR 067, section 2): RFQ's output is read as it is recorded: a group the catch-up ends part way
    /// through is held, not cut short, and the reported position stays before it.
    @Test
    @DisplayName("a group the catch-up ends part way through is held, not cut short")
    void aGroupPartWayThroughIsHeld() {
        QueueRfqEventReader journal = new QueueRfqEventReader();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(new RfqIds(16));
        long[] reported = {0L};
        poller.setReportedSink(position -> reported[0] = position);
        journal.offerAt(TestRfqEvent.of(RfqEvent.INVITATION).target(5).participant(DEALER_PARTICIPANT).rfq(4L)
                .group(0, 2), 3L);

        poller.catchUp();

        assertThat(reported[0]).as("not past the held group's head").isLessThan(3L);
    }

    /// ADR 065 (section 6): a check the start-up's catch-up reads, which no RISK_RESOLVED follows, is answered
    /// once the catch-up is done; one resolved is not.
    @Test
    @DisplayName("the catch-up answers only the risk checks still pending at its end")
    void theCatchUpAnswersOnlyThePendingRiskChecks() {
        QueueRfqEventReader journal = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(16);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        BoundedRfqTransport engine = new BoundedRfqTransport(10);
        poller.setRiskAnswers(new RfqRiskAnswers(new RfqPreTradeRisk(new KillSwitchRegistry(),
                mock(com.soliscode.market.api.MembershipService.class), null, new PositionStore(),
                new DailyVolumeStore(), new RfqTradesInFlight()), new RfqCommandOutbox(engine), ids, compId -> -1));

        journal.offer(TestRfqEvent.of(RfqEvent.RISK_CHECK).check(1L).rfq(4L));
        journal.offer(TestRfqEvent.of(RfqEvent.RISK_RESOLVED).check(1L).rfq(4L).status(RfqEvent.RISK_ENDED));
        journal.offer(TestRfqEvent.of(RfqEvent.RISK_CHECK).check(2L).rfq(5L));
        assertThat(poller.catchUp()).isZero();

        assertThat(engine.taken()).extracting(com.soliscode.market.api.RfqCommand::checkId).containsExactly(2L);
    }

    @Test
    @DisplayName("the reported position never passes a report still pending and moves on once it is sent")
    void theReportedPositionNeverPassesAReportStillPendingAndMovesOnOnceItIsSent() {
        QueueRfqEventReader journal = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(16);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1, 0, "REQ1");
        Session requester = session("REQ1");
        Map<Integer, Session> sessions = new HashMap<>();
        sessions.put(42, requester);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        List<Long> reported = new ArrayList<>();
        poller.setReportedSink(reported::add);
        Map<String, Session> live = new HashMap<>();
        poller.setOfflineRoute(compId -> null, live::get);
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
        seed.newQuote("DLR1", 7, "DLR-Q", rfqId);
        seed.participant(DEALER_PARTICIPANT, "DLR1"); // ADR 065: its CompID, from the journal
        live.put("DLR1", dealer);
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
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1, 0, "REQ1");
        Map<Integer, Session> sessions = new HashMap<>();
        sessions.put(42, session("REQ1"));
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        poller.setOfflineRoute(compId -> null, compId -> null);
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
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(REQUESTER_PARTICIPANT, "MY-QR", 1, 0, "REQ1");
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
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        seed.participant(REQUESTER_PARTICIPANT, "REQ1").participant(DEALER_PARTICIPANT, "DLR1");
        ids.onJournaled(TestRfqEvent.request(REQUESTER_PARTICIPANT, "MY-QR", 4L));
        Session requesterAway = session("REQ1");
        Session dealerAway = session("DLR1");
        Map<String, Session> held = Map.of("REQ1", requesterAway, "DLR1", dealerAway);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(journal, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        poller.setOfflineRoute(held::get, compId -> null);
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
