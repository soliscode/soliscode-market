package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteStatusReportEncoder;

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
            @Override public long price()          { return 100_0000L; }
            @Override public long quantity()       { return 50L; }
        };
    }

    private static Session mockSession() {
        Session s = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn("DEALER1");
        when(s.compositeKey()).thenReturn(key);
        // Successful send → non-negative position.
        when(s.trySend(any(QuoteStatusReportEncoder.class))).thenReturn(100L);
        when(s.trySend(any(ExecutionReportEncoder.class))).thenReturn(100L);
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

        queue.offer(event(1, 42));   // QuoteRequestBroadcast
        queue.offer(event(2, 42));   // QuoteStatusUpdate
        queue.offer(event(3, 42));   // QuotePresented
        queue.offer(event(4, 42));   // TradeExecuted
        queue.offer(event(5, 42));   // RfqCancelled/Expired
        queue.offer(event(6, 42));   // QuoteExpired
        queue.offer(event(99, 42));  // unknown type → log + skip

        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
        // 5 QSRs + 1 ER = 6 trySend calls; the unknown type triggers no send.
        verify(fixSession, org.mockito.Mockito.times(5)).trySend(any(QuoteStatusReportEncoder.class));
        verify(fixSession, org.mockito.Mockito.times(1)).trySend(any(ExecutionReportEncoder.class));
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

    @Test
    void buildRfqTerminal_status3_setsCanceledAndText() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(1);
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, Map.of(), registry);

        QuoteStatusReportEncoder enc = poller.buildRfqTerminal(event(5, 1, 3));
        assertThat(enc.quoteStatus()).isEqualTo(17); // Canceled
    }

    @Test
    void buildRfqTerminal_otherStatus_setsExpired() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(1);
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, Map.of(), registry);

        QuoteStatusReportEncoder enc = poller.buildRfqTerminal(event(5, 1, 0));
        assertThat(enc.quoteStatus()).isEqualTo(7); // Expired
    }

    @Test
    void buildQuoteRequestBroadcast_setsPending() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(1);
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, Map.of(), registry);

        QuoteStatusReportEncoder enc = poller.buildQuoteRequestBroadcast(event(1, 1));
        assertThat(enc.quoteStatus()).isEqualTo(10);
    }

    @Test
    void buildQuotePresented_setsAccepted() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(1);
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, Map.of(), registry);

        QuoteStatusReportEncoder enc = poller.buildQuotePresented(event(3, 1));
        assertThat(enc.quoteStatus()).isEqualTo(0);
    }

    @Test
    void buildTradeExecuted_setsFillFields() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(1);
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, Map.of(), registry);

        ExecutionReportEncoder enc = poller.buildTradeExecuted(event(4, 1));
        assertThat(enc.execType()).isEqualTo('F');
        assertThat(enc.ordStatus()).isEqualTo('2');
        assertThat(enc.side()).isEqualTo('1');
    }
}
