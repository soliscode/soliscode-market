package com.soliscode.market.app.config;

import java.nio.file.Path;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.EventLogCatchUpReader.CatchUpResult;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextLogWriter;
import com.soliscode.market.session.OrderContextStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Verifies the recovery sequence run by `SessionContextRecoveryHook` —
/// the wiring on which BOARD T-0056 / ADR 020 depends. The hook is
/// always constructed (so beans declaring
/// `@DependsOn("sessionContextRecoveryHook")` resolve regardless of
/// the persistence profile) but only runs the replay sequence when
/// both writer and reader are present.
@Tag("unit")
class SessionContextRecoveryHookTest {

    @TempDir
    @SuppressWarnings("NullAway")
    Path tempDir;

    @Test
    void persistenceDisabled_isNoOp_andLeavesStoreUntouched() {
        OrderContextStore store = new OrderContextStore();

        SessionContextRecoveryHook hook = new SessionContextRecoveryHook(store, null, null, null, null);

        assertThat(hook.persistenceEnabled()).isFalse();
        assertThat(store.size()).isZero();
    }

    @Test
    void persistenceDisabled_marksAcceptorRecoveryComplete() {
        OrderContextStore store = new OrderContextStore();
        com.soliscode.market.session.ArtioMarketAcceptor acceptor =
                mock(com.soliscode.market.session.ArtioMarketAcceptor.class);

        new SessionContextRecoveryHook(store, null, null, acceptor, null);

        verify(acceptor).setRecoveryComplete();
    }

    /// T-0236 (F-009 Rule P-20): recovered good-till-date orders are registered for expiry, the
    /// overdue ones are expired, and the logon hold is in place before the recovery gate opens.
    @Test
    void recoveredGoodTillDateOrders_areRegistered_andOverdueOnesHoldLogons_beforeTheGateOpens() {
        OrderContextStore store = new OrderContextStore();
        store.put(gtdOrder(1L, 4_000L));    // overdue at recovery
        store.put(gtdOrder(2L, 90_000L));   // not yet due
        java.util.List<Long> cancelled = new java.util.ArrayList<>();
        @SuppressWarnings("unchecked")
        com.soliscode.market.api.Transport<com.soliscode.market.api.MatchingCommand,
                com.soliscode.market.api.MatchingEvent> transport = mock(com.soliscode.market.api.Transport.class);
        org.mockito.Mockito.when(transport.send(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        @SuppressWarnings("unchecked")
        com.soliscode.market.api.Transport<com.soliscode.market.api.MatchingCommand,
                com.soliscode.market.api.MatchingEvent>[] shards = new com.soliscode.market.api.Transport[] {transport};
        com.soliscode.market.session.GtdExpiryMonitor monitor = new com.soliscode.market.session.GtdExpiryMonitor(
                new com.soliscode.market.session.SessionDispatcher(shards, new int[] {0, 0}),
                (sessionId, instrumentId, orderId) -> {
                    cancelled.add(orderId);
                    return mock(com.soliscode.market.api.MatchingCommand.class);
                }, () -> 10_000L);
        com.soliscode.market.session.ArtioMarketAcceptor acceptor =
                mock(com.soliscode.market.session.ArtioMarketAcceptor.class);

        new SessionContextRecoveryHook(store, null, null, acceptor, monitor);

        assertThat(cancelled).containsExactly(1L);
        assertThat(monitor.pendingCount()).as("the order not yet due waits for its expiry").isEqualTo(1);
        assertThat(monitor.overdueExpiryPending()).isTrue();
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(acceptor);
        order.verify(acceptor).setOverdueExpiryHold(org.mockito.ArgumentMatchers.any());
        order.verify(acceptor).setRecoveryComplete();
    }

    private static com.soliscode.market.session.MutableOrderContext gtdOrder(final long orderId, final long expireAt) {
        return new com.soliscode.market.session.MutableOrderContext(new com.soliscode.market.api.OrderContext(
                orderId, "ORD-" + orderId, 1, 1, 0, 0, 6, 10_000L, 100L, 0L, 0L, 1, 7, expireAt, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1");
    }

    @Test
    @SuppressWarnings("NullAway")
    void persistenceEnabled_replaysContextLog_andRunsCatchUp() {
        // Pre-populate a real OrderContextLogWriter — simulates a
        // prior process having written context records to disk before
        // the restart.
        Path logDir = tempDir.resolve("ocl");
        try (OrderContextLogWriter prior = new OrderContextLogWriter(logDir.toString())) {
            prior.appendPut(ctx(7L, "ORD-7", "CLIENT1"));
            prior.appendPut(ctx(8L, "ORD-8", "CLIENT2"));
        }

        // The hook does not call setLogWriter — that happens upstream
        // in `PersistenceConfiguration.orderContextLogWriter`. We
        // simulate that here so `store.replay()` knows where to read.
        OrderContextStore store = new OrderContextStore();
        OrderContextLogWriter writer = new OrderContextLogWriter(logDir.toString());
        store.setLogWriter(writer);
        EventLogCatchUpReader reader = mock(EventLogCatchUpReader.class);
        when(reader.catchUp()).thenReturn(new CatchUpResult(0L, 0L));

        try {
            SessionContextRecoveryHook hook =
                    new SessionContextRecoveryHook(store, writer, reader, null, null);

            // (a) Hook reports persistence enabled.
            assertThat(hook.persistenceEnabled()).isTrue();

            // (b) Replay populated the store from the durable log.
            assertThat(store.size()).isEqualTo(2);
            MutableOrderContext seven = store.findByCompIdAndClOrdId("CLIENT1", "ORD-7");
            assertThat(seven).isNotNull();
            assertThat(seven.orderId()).isEqualTo(7L);
            MutableOrderContext eight = store.findByCompIdAndClOrdId("CLIENT2", "ORD-8");
            assertThat(eight).isNotNull();
            assertThat(eight.orderId()).isEqualTo(8L);

            // (c) Catch-up was invoked exactly once.
            verify(reader).catchUp();
        } finally {
            writer.close();
        }
    }

    private static MutableOrderContext ctx(final long orderId, final String clOrdId, final String senderCompId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId,
                /* instrumentId */ 1, /* sessionId */ 1,
                /* side */ 0, /* orderType */ 2, /* tif */ 0,
                /* price */ 10_0000L, /* qty */ 100L,
                /* displayQty */ 0L, /* minQty */ 0L,
                /* accountId */ 0, /* firmId */ 0,
                /* gtdExpireAt */ 0L, /* receiptTimestampNs */ System.nanoTime(),
                /* expireDate */ null, /* stopPx */ 0L,
                /* pegType */ (byte) 0, /* pegOffset */ 0,
                /* pegLimitPrice */ 0L, /* placeholder */ 0);
        return new MutableOrderContext(immutable, "AAPL", null, senderCompId);
    }
}
