/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0425: the branches of [ArtioRfqResponsePoller] the message tests leave out: a refused response's
/// ids and side, an invitation's optional fields, a group that cannot be sent as one message, the
/// start-up catch-up's events that are not sent, and the poller thread itself.
@Tag("unit")
class ArtioRfqResponsePollerBranchesTest {

    private static final int REQUESTER = 42;
    private static final int DEALER = 43;

    /// An event with the fields a test sets.
    private static final class Ev implements RfqEvent {
        int type;
        int target = REQUESTER;
        int status;
        long rfqId;
        int side;
        long quantity;
        int quoteType = 1;
        long expireTimeMs;
        long requestRef;
        String text = "";
        int groupIndex;
        int groupSize;

        @Override public int eventType()       { return type; }
        @Override public int targetSessionId() { return target; }
        @Override public int status()          { return status; }
        @Override public long rfqId()          { return rfqId; }
        @Override public long quoteId()        { return 0L; }
        @Override public int instrumentId()    { return 1; }
        @Override public int side()            { return side; }
        @Override public long price()          { return 0L; }
        @Override public long quantity()       { return quantity; }
        @Override public int quoteType()       { return quoteType; }
        @Override public long expireTimeMs()   { return expireTimeMs; }
        @Override public long requestRef()     { return requestRef; }
        @Override public String text()         { return text; }
        @Override public int groupIndex()      { return groupIndex; }
        @Override public int groupSize()       { return groupSize; }
    }

    private final RfqIds ids = new RfqIds(8);
    private final RfqIdsSeed seed = new RfqIdsSeed(ids);

    private ArtioRfqResponsePoller poller(final QueueRfqEventReader queue, final Map<Integer, Session> sessions) {
        ArtioRfqResponsePoller p = new ArtioRfqResponsePoller(queue, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        p.setRfqIds(ids);
        return p;
    }

    private static Ev event(final int type, final int target, final long rfqId) {
        Ev e = new Ev();
        e.type = type;
        e.target = target;
        e.rfqId = rfqId;
        return e;
    }

    private static Session session() {
        Session s = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn("CLIENT");
        when(s.compositeKey()).thenReturn(key);
        when(s.trySend(any(Encoder.class))).thenReturn(100L);
        return s;
    }

    private static String fix(final Encoder enc) {
        return "|" + ArtioOutboundTestSupport.encode(enc).toString().replace('\u0001', '|');
    }

    // ------------------------------------------------------- refused response

    @Test
    @DisplayName("a refused response names the hit's QuoteRespID, else the RFQ's QuoteReqID, and the RFQ's side")
    void aRefusedResponseNamesTheHitOrTheRfqAndItsSide() {
        ArtioRfqResponsePoller p = poller(new QueueRfqEventReader(), Map.of());
        long rfqId = seed.openRfq(REQUESTER, "MY-QR", 1, 1, "CLIENT");

        Ev hit = event(RfqEvent.RESPONSE_REJECTED, REQUESTER, rfqId);
        hit.requestRef = seed.response("HIT-1");
        hit.text = "Quote not found";
        assertThat(fix(p.buildResponseRejected(hit))).contains("|11=HIT-1|", "|693=HIT-1|", "|54=1|",
                "|58=Quote not found|", "|150=8|", "|39=8|");

        Ev noHit = event(RfqEvent.RESPONSE_REJECTED, REQUESTER, rfqId);
        noHit.side = -1;
        assertThat(fix(p.buildResponseRejected(noHit))).as("the RFQ's own side").contains("|11=MY-QR|", "|54=2|")
                .doesNotContain("|693=");

        Ev unknown = event(RfqEvent.RESPONSE_REJECTED, REQUESTER, 999L);
        unknown.side = -1;
        assertThat(fix(p.buildResponseRejected(unknown))).as("no RFQ: a two-way side").contains("|54=7|")
                .doesNotContain("|11=");
    }

    // ------------------------------------------------------------ invitation

    @Test
    @DisplayName("an invitation carries side size QuoteType and ExpireTime only where the RFQ has them")
    void anInvitationCarriesItsOptionalFieldsOnlyWhereTheRfqHasThem() {
        ArtioRfqResponsePoller p = poller(new QueueRfqEventReader(), Map.of());
        long rfqId = seed.openRfq(REQUESTER, "MY-QR", 1);

        Ev full = event(RfqEvent.INVITATION, DEALER, rfqId);
        full.side = 1;
        full.quantity = 50L;
        full.expireTimeMs = 4_102_444_800_000L;
        assertThat(fix(p.buildInvitation(full))).contains("|54=2|", "|38=50|", "|537=1|", "|126=");

        Ev bare = event(RfqEvent.INVITATION, DEALER, rfqId);
        bare.side = 2;
        bare.quantity = 50L;
        bare.status = RfqEvent.INVITATION_SIZE_HIDDEN;
        bare.quoteType = -1;
        assertThat(fix(p.buildInvitation(bare))).as("two-way, size hidden, no QuoteType asked, no expiry")
                .doesNotContain("|54=", "|38=", "|537=", "|126=");
    }

    // ----------------------------------------------------------------- groups

    @Test
    @DisplayName("a group to a target with no session, or of a type not sent as one message, is not sent")
    void aGroupThatCannotBeSentAsOneMessageIsNotSent() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Session dealer = session();
        Map<Integer, Session> sessions = new HashMap<>();
        sessions.put(DEALER, dealer);
        ArtioRfqResponsePoller p = poller(queue, sessions);
        long rfqId = seed.openRfq(REQUESTER, "MY-QR", 1);
        for (int i = 0; i < 2; i++) {
            Ev away = event(RfqEvent.INVITATION, 77, rfqId);
            away.groupIndex = i;
            away.groupSize = 2;
            queue.offer(away);
        }
        for (int i = 0; i < 2; i++) {
            Ev status = event(RfqEvent.QUOTE_STATUS, DEALER, rfqId);
            status.groupIndex = i;
            status.groupSize = 2;
            queue.offer(status);
        }
        p.drainAll();

        verify(dealer, never()).trySend(any(Encoder.class));
    }

    @Test
    @DisplayName("a group whose send fails is dropped and the poller goes on")
    void aGroupWhoseSendFailsIsDroppedAndThePollerGoesOn() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Session dealer = session();
        when(dealer.trySend(any(Encoder.class))).thenThrow(new IllegalStateException("closed"))
                .thenReturn(100L);
        ArtioRfqResponsePoller p = poller(queue, Map.of(DEALER, dealer));
        long rfqId = seed.openRfq(REQUESTER, "MY-QR", 1);
        for (int i = 0; i < 2; i++) {
            Ev line = event(RfqEvent.INVITATION, DEALER, rfqId);
            line.groupIndex = i;
            line.groupSize = 2;
            queue.offer(line);
        }
        queue.offer(event(RfqEvent.INVITATION, DEALER, rfqId));
        p.drainAll();

        verify(dealer, times(2)).trySend(any(Encoder.class));
        assertThat(queue.isEmpty()).isTrue();
    }

    // --------------------------------------------------------------- start-up

    @Test
    @DisplayName("at start-up the engine's own records are not sent, nor an event with no session, and a "
            + "failing send or listener stops nothing")
    void atStartUpWhatCannotBeSentIsSkipped() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Session requester = session();
        when(requester.trySend(any(Encoder.class))).thenThrow(new IllegalStateException("closed"))
                .thenReturn(100L);
        ArtioRfqResponsePoller p = poller(queue, Map.of(REQUESTER, requester));
        p.addTradeListener(new RfqTradeListener() {
            @Override
            public void onJournaled(final RfqEvent event, final long position) {
                throw new IllegalStateException("listener down");
            }
        });
        long rfqId = seed.openRfq(REQUESTER, "MY-QR", 1);
        queue.offer(event(RfqEvent.ENDED_RECORD, REQUESTER, rfqId));
        queue.offer(event(RfqEvent.QUOTE_STATUS, 77, rfqId));
        queue.offer(event(RfqEvent.QUOTE_STATUS, REQUESTER, rfqId));
        queue.offer(event(RfqEvent.EOD_CUT, REQUESTER, rfqId));
        queue.offer(event(RfqEvent.QUOTE_STATUS, REQUESTER, rfqId));

        assertThat(p.catchUp()).as("the first send failed; the second went").isEqualTo(1);
        verify(requester, times(2)).trySend(any(Encoder.class));
        assertThat(queue.isEmpty()).isTrue();
    }

    // ----------------------------------------------------------------- thread

    @Test
    @DisplayName("the poller thread sends what is journaled and what was waiting for its session")
    void thePollerThreadSendsWhatIsJournaledAndWhatWasWaiting() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Session dealer = session();
        Session requester = session();
        Map<Integer, Session> sessions = new ConcurrentHashMap<>();
        sessions.put(DEALER, dealer);
        ArtioRfqResponsePoller p = poller(queue, sessions);
        long rfqId = seed.openRfq(REQUESTER, "MY-QR", 1);
        queue.offer(event(RfqEvent.INVITATION, DEALER, rfqId));
        queue.offer(event(RfqEvent.TRADE_EXECUTED, REQUESTER, rfqId));
        p.start();
        try {
            verify(dealer, timeout(5_000)).trySend(any(Encoder.class));
            sessions.put(REQUESTER, requester);
            verify(requester, timeout(5_000)).trySend(any(Encoder.class));
        } finally {
            p.stop();
        }
    }
}
