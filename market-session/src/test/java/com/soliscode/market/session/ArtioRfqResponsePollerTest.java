package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// Tests for [ArtioRfqResponsePoller]. Uses `drainAll()` so each
/// message-building path executes synchronously, then verifies that
/// the per-event-type encoder is handed to `Session.trySend`.
@Tag("unit")
class ArtioRfqResponsePollerTest {

    private static RfqEvent event(final int type, final int targetId) {
        return event(type, targetId, /* status */ 0);
    }

    private static RfqEvent event(final int type, final int targetId, final int status) {
        return event(type, targetId, status, 1L, 99L);
    }

    private static RfqEvent event(final int type, final int targetId, final int status, final long rfqId,
            final long quoteId) {
        return new RfqEvent() {
            @Override public int eventType()       { return type; }
            @Override public int targetSessionId() { return targetId; }
            @Override public int status()          { return status; }
            @Override public long rfqId()          { return rfqId; }
            @Override public long quoteId()        { return quoteId; }
            @Override public int instrumentId()    { return 1; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return 100_000_000_000L; }
            @Override public long quantity()       { return 50L; }
            @Override public long offerPrice()     { return 101_000_000_000L; }
            @Override public long bidSize()        { return 50L; }
            @Override public long offerSize()      { return 50L; }
            @Override public long expireTimeMs()   { return 1_000L; }
            @Override public int quoteType()       { return 1; }
        };
    }

    private static Session mockSession() {
        Session s = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn("DEALER1");
        when(s.compositeKey()).thenReturn(key);
        // Successful send → non-negative position.
        when(s.trySend(any(Encoder.class))).thenReturn(100L);
        return s;
    }

    @Test
    void poller_drains_allEventTypes_andSendsViaSession() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(64);
        Session fixSession = mockSession();
        Map<Integer, Session> sessionMap = new HashMap<>();
        sessionMap.put(42, fixSession);

        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, registry);

        for (int type = RfqEvent.INVITATION; type <= RfqEvent.REQUEST_ACCEPTED; type++) {
            queue.offer(event(type, 42));
        }
        queue.offer(event(99, 42));  // unknown type → log + skip

        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
        verify(fixSession, org.mockito.Mockito.times(9)).trySend(any(Encoder.class));
    }

    @Test
    void poller_ignoresEvent_whenTargetIdNotInSessionMap() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(16);
        Map<Integer, Session> sessionMap = new HashMap<>();
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, registry);

        queue.offer(event(1, 99));
        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void anEventForATargetWithNoSession_isNeverSentToASessionOfTheSameFirmId() {
        // T-0301 (#292): the poller used to fall back to a session whose firm id equalled the
        // target, so an event for a target id that was not a logged-on session (the winning
        // dealer's fill under ANONYMOUS went to such an id) could reach another participant.
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(16);
        Session fixSession = mockSession();
        Map<Integer, Session> sessionMap = new HashMap<>();
        sessionMap.put(5, fixSession);
        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", "DEALER1", 6, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), false));
        registry.bindSessionId(5, Objects.requireNonNull(registry.get("MARKET", "DEALER1")));
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, registry);

        queue.offer(event(2, 6));
        poller.drainAll();

        verifyNoInteractions(fixSession);
    }

    @Test
    void theRequester_seesItsOwnQuoteReqId_andTheVenuesQuoteIds() {
        RfqIds ids = new RfqIds(4);
        long rfqId = ids.openRfq(42, "MY-QR", 1);
        long quoteId = ids.newQuote(7, "DLR-Q", rfqId);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(new MpscArrayQueue<>(1), Map.of(),
                new SessionRegistry());
        poller.setRfqIds(ids);

        RfqEvent toRequester = event(2, 42, 0, rfqId, quoteId);
        assertThat(poller.quoteReqIdFor(toRequester)).isEqualTo("MY-QR");
        assertThat(poller.quoteIdFor(toRequester)).isEqualTo("Q" + quoteId);

        RfqEvent toDealer = event(2, 7, 0, rfqId, quoteId);
        assertThat(poller.quoteReqIdFor(toDealer)).isEqualTo("R" + rfqId);
        assertThat(poller.quoteIdFor(toDealer)).isEqualTo("DLR-Q");

        assertThat(poller.quoteIdFor(event(2, 7, 0, rfqId, 0L))).as("no quote").isNull();
    }

    @Test
    void sessionMap_returnsLiveReference() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(8);
        Map<Integer, Session> sessionMap = new HashMap<>();
        sessionMap.put(1, mockSession());
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, registry);

        assertThat(poller.sessionMap()).isSameAs(sessionMap);
    }

    private ArtioRfqResponsePoller pollerWith(final RfqIds ids) {
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(new MpscArrayQueue<>(1), Map.of(),
                new SessionRegistry());
        poller.setRfqIds(ids);
        return poller;
    }

    @Test
    void theInvitation_isAQuoteRequest_withTheInstrumentSideQuantityAndExpiry() {
        RfqIds ids = new RfqIds(4);
        long rfqId = ids.openRfq(42, "MY-QR", 1);
        ArtioRfqResponsePoller poller = pollerWith(ids);

        String fix = fix(poller.buildInvitation(event(RfqEvent.INVITATION, 7, 0, rfqId, 0L)));

        assertThat(fix).contains("|35=R|", "|131=R" + rfqId + "|", "|55=1|", "|54=1|", "|38=50|",
                "|126=19700101-00:00:01.000|", "|58=Invitation to quote|");
    }

    @Test
    void aPresentedQuote_isAQuote_underTheVenuesQuoteId_withBothSides() {
        RfqIds ids = new RfqIds(4);
        long rfqId = ids.openRfq(42, "MY-QR", 1);
        long quoteId = ids.newQuote(7, "DLR-Q", rfqId);

        String fix = fix(pollerWith(ids).buildPresentedQuote(event(RfqEvent.QUOTE_PRESENTED, 42, 0, rfqId, quoteId)));

        assertThat(fix).contains("|35=S|", "|131=MY-QR|", "|117=Q" + quoteId + "|", "|132=100|", "|133=101|",
                "|134=50|", "|135=50|", "|537=1|", "|62=19700101-00:00:01.000|");
    }

    @Test
    void theRequestersFill_echoesItsHit_andIsMarkedPreviouslyQuoted() {
        RfqIds ids = new RfqIds(4);
        long rfqId = ids.openRfq(42, "MY-QR", 1);
        long quoteId = ids.newQuote(7, "DLR-Q", rfqId);
        ids.recordHit(rfqId, "HIT-1");
        ArtioRfqResponsePoller poller = pollerWith(ids);

        String requester = fix(poller.buildTradeExecuted(event(RfqEvent.TRADE_EXECUTED, 42, 0, rfqId, quoteId)));
        String dealer = fix(poller.buildTradeExecuted(event(RfqEvent.TRADE_EXECUTED, 7, 0, rfqId, quoteId)));

        assertThat(requester).contains("|35=8|", "|11=HIT-1|", "|693=HIT-1|", "|40=D|", "|150=F|", "|55=1|",
                "|38=50|", "|32=50|", "|31=100|", "|37=R" + rfqId + "-1|", "|17=R" + rfqId + "-E1|");
        assertThat(requester).containsPattern("\\|75=\\d{8}\\|").containsPattern("\\|60=\\d{8}-");
        assertThat(dealer).contains("|11=DLR-Q|", "|37=R" + rfqId + "-2|").doesNotContain("|693=");
    }

    @Test
    void aDealerNotice_isAQuoteResponse_withTheDealersOwnQuoteId() {
        RfqIds ids = new RfqIds(4);
        long rfqId = ids.openRfq(42, "MY-QR", 1);
        long quoteId = ids.newQuote(7, "DLR-Q", rfqId);

        String fix = fix(pollerWith(ids).buildDealerNotice(event(RfqEvent.DEALER_NOTICE, 7, 5, rfqId, quoteId)));

        assertThat(fix).contains("|35=AJ|", "|131=R" + rfqId + "|", "|117=DLR-Q|", "|694=5|", "|55=1|");
    }

    @Test
    void aRefusedRequest_isAQuoteRequestReject_withItsReason() {
        RfqIds ids = new RfqIds(4);
        long rfqId = ids.openRfq(42, "MY-QR", 1);

        String fix = fix(pollerWith(ids).buildRequestReject(event(RfqEvent.REQUEST_REJECTED, 42, 8, rfqId, 0L)));

        assertThat(fix).contains("|35=AG|", "|131=MY-QR|", "|658=8|", "|55=1|");
    }

    @Test
    void theRfqsEnd_isAStatusReportWithoutQuoteId() {
        RfqIds ids = new RfqIds(4);
        long rfqId = ids.openRfq(42, "MY-QR", 1);

        String fix = fix(pollerWith(ids).buildQuoteStatus(event(RfqEvent.RFQ_ENDED, 42, 7, rfqId, 99L), false));

        assertThat(fix).contains("|35=AI|", "|131=MY-QR|", "|297=7|").doesNotContain("|117=");
    }

    private static String fix(final Encoder enc) {
        return "|" + ArtioOutboundTestSupport.encode(enc).toString().replace('\u0001', '|');
    }
}
