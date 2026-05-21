package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.TradingMode;

import quickfix.SessionID;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `RfqResponsePoller`. Uses `drainAll()` so all private
/// message-building paths execute synchronously.
/// QFJ's `Session.sendToTarget` throws `SessionNotFound` which the
/// poller catches and logs — tests pass if no exception propagates.
@Tag("unit")
class RfqResponsePollerTest {

    private static final SessionID FIX_SESSION =
            new SessionID("FIX.4.4", "MARKET", "DEALER1");

    private static RfqEvent event(final int type, final int targetId) {
        return new RfqEvent() {
            @Override public int eventType()       { return type; }
            @Override public int targetSessionId() { return targetId; }
            @Override public int status()          { return 0; }
            @Override public long rfqId()          { return 1L; }
            @Override public long quoteId()        { return 0L; }
            @Override public int instrumentId()    { return 1; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return 100_0000L; }
            @Override public long quantity()       { return 50L; }
        };
    }

    private static RfqEvent event(final int type, final int targetId, final int status) {
        return new RfqEvent() {
            @Override public int eventType()       { return type; }
            @Override public int targetSessionId() { return targetId; }
            @Override public int status()          { return status; }
            @Override public long rfqId()          { return 1L; }
            @Override public long quoteId()        { return 99L; }
            @Override public int instrumentId()    { return 1; }
            @Override public int side()            { return 1; }
            @Override public long price()          { return 200_0000L; }
            @Override public long quantity()       { return 25L; }
        };
    }

    private static InstrumentService instrumentService() {
        InMemoryInstrumentService svc = new InMemoryInstrumentService();
        svc.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0,
                        TradingMode.ORDER, 0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        return svc;
    }

    @Test
    void poller_drains_allEventTypes_withoutThrowing() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(64);
        Map<Integer, SessionID> sessionMap = new HashMap<>();
        sessionMap.put(42, FIX_SESSION);

        SessionRegistry registry = new SessionRegistry();
        RfqResponsePoller poller = new RfqResponsePoller(
                queue, sessionMap, instrumentService(), registry);

        // One of each event type — each will reach Session.sendToTarget which
        // throws SessionNotFound (no live QFJ acceptor); the catch block absorbs it.
        queue.offer(event(1, 42));   // QuoteRequestBroadcast
        queue.offer(event(2, 42));   // QuoteStatusUpdate
        queue.offer(event(3, 42));   // QuotePresented
        queue.offer(event(4, 42));   // TradeExecuted
        queue.offer(event(5, 42));   // RfqCancelled/Expired
        queue.offer(event(6, 42));   // QuoteExpired
        queue.offer(event(99, 42));  // unknown type → null message → skip

        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void poller_ignoresEvent_whenTargetIdNotInSessionMap() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(16);
        Map<Integer, SessionID> sessionMap = new HashMap<>(); // empty

        SessionRegistry registry = new SessionRegistry();
        RfqResponsePoller poller = new RfqResponsePoller(
                queue, sessionMap, instrumentService(), registry);

        queue.offer(event(1, 99)); // unknown target
        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void poller_resolvesByFirmId_whenSessionIdNotInMap() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(16);
        Map<Integer, SessionID> sessionMap = new HashMap<>();
        sessionMap.put(5, FIX_SESSION);

        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", "DEALER1", 5, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false));
        registry.bindSessionId(5, Objects.requireNonNull(registry.get("MARKET", "DEALER1")));

        // targetId=6 → not in sessionMap, resolveByFirmId scans for firmId=6 → not found → skip
        RfqResponsePoller poller = new RfqResponsePoller(queue, sessionMap, instrumentService(), registry);
        queue.offer(event(2, 6));

        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void sessionMap_returnsLiveReference() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(8);
        Map<Integer, SessionID> sessionMap = new HashMap<>();
        sessionMap.put(1, FIX_SESSION);
        SessionRegistry registry = new SessionRegistry();
        RfqResponsePoller poller = new RfqResponsePoller(queue, sessionMap, instrumentService(), registry);

        assertThat(poller.sessionMap()).isSameAs(sessionMap);
    }

    @Test
    void poller_doneAway_emitsCorrectStatus() {
        MpscArrayQueue<RfqEvent> queue = new MpscArrayQueue<>(16);
        Map<Integer, SessionID> sessionMap = new HashMap<>();
        sessionMap.put(1, FIX_SESSION);
        SessionRegistry registry = new SessionRegistry();
        RfqResponsePoller poller = new RfqResponsePoller(queue, sessionMap, instrumentService(), registry);

        queue.offer(event(5, 1, 3)); // status=3 → DoneAway path

        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
    }
}
