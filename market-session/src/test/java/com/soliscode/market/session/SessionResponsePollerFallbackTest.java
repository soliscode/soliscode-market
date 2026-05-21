package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Transport;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// Verifies the consumer-side fallback for cross-process restart
/// recovery (ADR 020 / TD-26): when the orderId-encoded sessionId
/// no longer maps to an active SessionHandler, the poller resolves
/// the live sessionId via `OrderContextStore.findByOrderId`'s
/// senderCompID + `SessionRegistry.sessionIdForCompId`.
@Tag("unit")
class SessionResponsePollerFallbackTest {

    private static final int OLD_SESSION_ID = 7;
    private static final int NEW_SESSION_ID = 9;
    private static final long ORDER_ID = encodeOrderId(OLD_SESSION_ID, 0xCAFEL);
    private static final String CLIENT_COMP_ID = "CLIENT-A";
    private static final String ACCEPTOR_COMP_ID = "MARKET";

    @Test
    void fastPath_dispatchesToEncodedSessionId_withoutFallback() {
        // Steady-state: encoded sessionId resolves directly.
        SessionHandler liveHandler = mock(SessionHandler.class);
        Map<Integer, SessionHandler> active = new HashMap<>();
        active.put(OLD_SESSION_ID, liveHandler);

        OrderContextStore store = new OrderContextStore();
        SessionRegistry registry = new SessionRegistry();
        SessionResponsePoller poller = newPoller(active, store, registry);

        poller.routeToSession(fillEvent(ORDER_ID));

        verify(liveHandler).processExecReport(any());
    }

    @Test
    void fallback_resolvesByCompId_whenEncodedSessionIdStale() {
        // Restart-survivor: encoded sessionId (OLD) is stale; the
        // participant has reconnected on NEW. The OrderContext
        // captured at submission carries the senderCompID; the
        // SessionRegistry now maps that compId to NEW.
        SessionHandler liveHandler = mock(SessionHandler.class);
        Map<Integer, SessionHandler> active = new HashMap<>();
        active.put(NEW_SESSION_ID, liveHandler);  // OLD is gone

        OrderContextStore store = new OrderContextStore();
        store.put(restartSurvivorContext(ORDER_ID, OLD_SESSION_ID, CLIENT_COMP_ID));

        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo(
                ACCEPTOR_COMP_ID, CLIENT_COMP_ID, 0,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        registry.bindSessionId(NEW_SESSION_ID,
                Objects.requireNonNull(registry.get(ACCEPTOR_COMP_ID, CLIENT_COMP_ID)));

        SessionResponsePoller poller = newPoller(active, store, registry);

        poller.routeToSession(fillEvent(ORDER_ID));

        verify(liveHandler).processExecReport(any());
    }

    @Test
    void fallback_returnsNull_whenContextHasNoSenderCompId() {
        // Pre-F-035 context with senderCompID=null cannot be resolved
        // via the fallback. The fallback returns null and the event
        // is dropped (existing behaviour for unrouteable events).
        SessionHandler liveHandler = mock(SessionHandler.class);
        Map<Integer, SessionHandler> active = new HashMap<>();
        active.put(NEW_SESSION_ID, liveHandler);

        OrderContextStore store = new OrderContextStore();
        store.put(restartSurvivorContext(ORDER_ID, OLD_SESSION_ID, null));

        SessionRegistry registry = new SessionRegistry();
        SessionResponsePoller poller = newPoller(active, store, registry);

        poller.routeToSession(fillEvent(ORDER_ID));

        verify(liveHandler, never()).processExecReport(any());
    }

    @Test
    void fallback_returnsNull_whenParticipantHasNotReconnected() {
        // Restart-survivor whose participant has not yet logged back
        // in. SessionRegistry has no live mapping; the fallback
        // returns null. ER is dropped — the existing CancelAll
        // bookkeeping branch still fires against the encoded
        // sessionId for the disconnected-cancel-all gate.
        Map<Integer, SessionHandler> active = new HashMap<>();

        OrderContextStore store = new OrderContextStore();
        store.put(restartSurvivorContext(ORDER_ID, OLD_SESSION_ID, CLIENT_COMP_ID));

        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo(
                ACCEPTOR_COMP_ID, CLIENT_COMP_ID, 0,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        // bindSessionId NOT called — participant has not reconnected

        SessionResponsePoller poller = newPoller(active, store, registry);

        poller.routeToSession(fillEvent(ORDER_ID));
        // No assertion on handler — there is no live handler to invoke.
        // The lack of NPE is itself the success criterion.
    }

    @Test
    void fallback_skipped_whenStoreOrRegistryNull() {
        // Older callers (and the legacy 7-arg constructor) wire
        // `null` for store + registry; the fallback is skipped.
        Map<Integer, SessionHandler> active = new HashMap<>();
        SessionResponsePoller poller = newPollerWithoutFallback(active);

        // Should not throw — handler is null, no fallback attempted.
        poller.routeToSession(fillEvent(ORDER_ID));
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static SessionResponsePoller newPoller(
            final Map<Integer, SessionHandler> activeSessions,
            final OrderContextStore store,
            final SessionRegistry registry) {
        return new SessionResponsePoller(
                activeSessions,
                fakeTransport(),
                new PendingCancelAllRegistry(),
                mock(TradePairingCoordinator.class),
                mock(ExposureReleaseHandler.class),
                mock(PositionFillHandler.class),
                /* sessionTradingStateCache */ null,
                store,
                registry);
    }

    private static SessionResponsePoller newPollerWithoutFallback(
            final Map<Integer, SessionHandler> activeSessions) {
        return new SessionResponsePoller(
                activeSessions,
                fakeTransport(),
                new PendingCancelAllRegistry(),
                mock(TradePairingCoordinator.class),
                mock(ExposureReleaseHandler.class),
                mock(PositionFillHandler.class),
                /* sessionTradingStateCache */ null,
                /* orderContextStore */ null,
                /* sessionRegistry */ null);
    }

    private static MutableOrderContext restartSurvivorContext(
            final long orderId, final int oldSessionId, final @Nullable String senderCompID) {
        OrderContext immutable = new OrderContext(
                orderId, "CL-" + orderId,
                /* instrumentId */ 1, oldSessionId,
                /* side */ 0, /* orderType */ 2, /* tif */ 1,
                /* price */ 10_0000L, /* qty */ 100L,
                /* displayQty */ 0L, /* minQty */ 0L,
                /* accountId */ 0, /* firmId */ 0,
                /* gtdExpireAt */ 0L,
                /* receiptTimestampNs */ System.nanoTime(),
                /* expireDate */ null,
                /* stopPx */ 0L, /* pegType */ (byte) 0,
                /* pegOffset */ 0, /* pegLimitPrice */ 0L,
                /* placeholder */ 0);
        return new MutableOrderContext(immutable, "AAPL", null, senderCompID);
    }

    private static MatchingEvent fillEvent(final long orderId) {
        return new MatchingEvent() {
            @Override public int eventType() { return 0; }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return 0; }
            @Override public long fillPrice() { return 0; }
            @Override public long fillQuantity() { return 0; }
            @Override public long leavesQuantity() { return 0; }
            @Override public long cumulativeQuantity() { return 0; }
            @Override public long eventSeqNo() { return 0; }
            @Override public long receiptTimestampNs() { return 0; }
            @Override public long executionTimestampNs() { return 0; }
            @Override public String clOrdId() { return ""; }
        };
    }

    private static long encodeOrderId(final int sessionId, final long lower48) {
        return ((long) sessionId << 48) | (lower48 & 0x0000_FFFF_FFFF_FFFFL);
    }

    private static MatchingEvent any() {
        return ArgumentMatchers.any(MatchingEvent.class);
    }

    @SuppressWarnings("unchecked")
    private static Transport<MatchingCommand, MatchingEvent> fakeTransport() {
        return mock(Transport.class);
    }
}
