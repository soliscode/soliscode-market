/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.function.Supplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.EventLogCatchUpReader.CatchUpResult;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextLogWriter;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionRegistry;

import uk.co.real_logic.artio.engine.FixEngine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// The two steps of the recovery, [OrderContextRecovery] and then [SessionContextRecoveryHook] (T-0056,
/// ADR 020, T-0182). Both are always constructed, and replay only with persistence.
@Tag("unit")
class SessionContextRecoveryHookTest {

    @TempDir
    @SuppressWarnings("NullAway")
    Path tempDir;

    @Test
    @DisplayName("persistence disabled is no op and leaves store untouched")
    void persistenceDisabledIsNoOpAndLeavesStoreUntouched() {
        OrderContextStore store = new OrderContextStore();

        OrderContextRecovery recovery = noPersistence(store);
        new SessionContextRecoveryHook(recovery, store, null, null);

        assertThat(recovery.persistenceEnabled()).isFalse();
        assertThat(recovery.catchUpResult()).isNull();
        assertThat(store.size()).isZero();
    }

    @Test
    @DisplayName("persistence disabled marks acceptor recovery complete")
    void persistenceDisabledMarksAcceptorRecoveryComplete() {
        OrderContextStore store = new OrderContextStore();
        com.soliscode.market.session.ArtioMarketAcceptor acceptor =
                mock(com.soliscode.market.session.ArtioMarketAcceptor.class);

        new SessionContextRecoveryHook(noPersistence(store), store, acceptor, null);

        verify(acceptor).setRecoveryComplete();
    }

    /// T-0236 (F-009 Rule P-20): recovered good-till-date orders are registered for expiry, the
    /// overdue ones are expired, and the logon hold is in place before the recovery gate opens.
    @Test
    @DisplayName("recovered good till date orders are registered and overdue ones hold logons before the gate opens")
    void recoveredGoodTillDateOrdersAreRegisteredAndOverdueOnesHoldLogonsBeforeTheGateOpens() {
        OrderContextStore store = new OrderContextStore();
        store.put(gtdOrder(1L, 4_000L));    // overdue at recovery
        store.put(gtdOrder(2L, 90_000L));   // not yet due
        java.util.List<Long> cancelled = new java.util.ArrayList<>();
        @SuppressWarnings("unchecked")
        com.soliscode.market.api.Transport<com.soliscode.market.api.MatchingCommand,
                com.soliscode.market.api.MatchingEvent> transport = mock(com.soliscode.market.api.Transport.class);
        org.mockito.Mockito.when(transport.send(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong())).thenReturn(true); // T-0543: with the client's sequence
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

        new SessionContextRecoveryHook(noPersistence(store), store, acceptor, monitor);

        assertThat(cancelled).containsExactly(1L);
        assertThat(monitor.pendingCount()).as("the order not yet due waits for its expiry").isEqualTo(1);
        assertThat(monitor.overdueExpiryPending()).isTrue();
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(acceptor);
        order.verify(acceptor).setOverdueExpiryHold(org.mockito.ArgumentMatchers.any());
        order.verify(acceptor).setRecoveryComplete();
    }

    /// T-0251: as in the venue, the monitor's own thread is running when the hook recovers the
    /// orders, and the overdue order holds logons. (That the monitor's thread cannot take the
    /// order first is `GtdExpiryMonitorTest`'s subject; this checks the hook uses the one step.)
    @Test
    @DisplayName("an overdue order holds logons also when the monitors thread is already running")
    void anOverdueOrderHoldsLogonsAlsoWhenTheMonitorsThreadIsAlreadyRunning() {
        for (int attempt = 0; attempt < 20; attempt++) {
            OrderContextStore store = new OrderContextStore();
            store.put(gtdOrder(1L, 4_000L));
            @SuppressWarnings("unchecked")
            com.soliscode.market.api.Transport<com.soliscode.market.api.MatchingCommand,
                    com.soliscode.market.api.MatchingEvent> transport =
                    mock(com.soliscode.market.api.Transport.class);
            org.mockito.Mockito.when(transport.send(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong())).thenReturn(true); // T-0543: with the client's sequence
            @SuppressWarnings("unchecked")
            com.soliscode.market.api.Transport<com.soliscode.market.api.MatchingCommand,
                    com.soliscode.market.api.MatchingEvent>[] shards =
                    new com.soliscode.market.api.Transport[] {transport};
            com.soliscode.market.session.GtdExpiryMonitor monitor =
                    new com.soliscode.market.session.GtdExpiryMonitor(
                            new com.soliscode.market.session.SessionDispatcher(shards, new int[] {0, 0}),
                            (sessionId, instrumentId, orderId) ->
                                    mock(com.soliscode.market.api.MatchingCommand.class),
                            () -> 10_000L);
            monitor.start();
            try {
                new SessionContextRecoveryHook(noPersistence(store), store, null, monitor);

                assertThat(monitor.overdueExpiryPending()).as("attempt %d: logons are held", attempt).isTrue();
                assertThat(monitor.expiredAtRecovery()).isEqualTo(1);
            } finally {
                monitor.stop();
            }
        }
    }

    /// T-0242 (ADR-040, "Catch up"): a venue restarted after an instrument's close expires, before
    /// logons, the good-till-date orders that close would have expired.
    @Test
    @DisplayName("restarted after the close orders due before the next open are expired before logons")
    void restartedAfterTheCloseOrdersDueBeforeTheNextOpenAreExpiredBeforeLogons() {
        java.time.ZoneId utc = java.time.ZoneId.of("UTC");
        // Monday 2026-01-05 at 18:00 UTC: the default schedule closed at 16:00.
        java.time.Instant now = java.time.Instant.parse("2026-01-05T18:00:00Z");
        long endOfToday = java.time.Instant.parse("2026-01-06T00:00:00Z").toEpochMilli();
        long endOfTomorrow = java.time.Instant.parse("2026-01-07T00:00:00Z").toEpochMilli();
        OrderContextStore store = new OrderContextStore();
        store.put(gtdOrder(1L, endOfToday));      // good till today: due before tomorrow's 09:30 open
        store.put(gtdOrder(2L, endOfTomorrow));   // good till tomorrow
        java.util.List<Long> cancelled = new java.util.ArrayList<>();
        @SuppressWarnings("unchecked")
        com.soliscode.market.api.Transport<com.soliscode.market.api.MatchingCommand,
                com.soliscode.market.api.MatchingEvent> transport = mock(com.soliscode.market.api.Transport.class);
        org.mockito.Mockito.when(transport.send(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong())).thenReturn(true); // T-0543: with the client's sequence
        @SuppressWarnings("unchecked")
        com.soliscode.market.api.Transport<com.soliscode.market.api.MatchingCommand,
                com.soliscode.market.api.MatchingEvent>[] shards = new com.soliscode.market.api.Transport[] {transport};
        com.soliscode.market.session.GtdExpiryMonitor monitor = new com.soliscode.market.session.GtdExpiryMonitor(
                new com.soliscode.market.session.SessionDispatcher(shards, new int[] {0, 0}),
                (sessionId, instrumentId, orderId) -> {
                    cancelled.add(orderId);
                    return mock(com.soliscode.market.api.MatchingCommand.class);
                }, now::toEpochMilli);
        TradingSessions sessions = new TradingSessions(
                instrumentId -> InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults(), utc,
                () -> com.soliscode.market.api.TradingCalendar.WEEKDAYS);
        monitor.setNextOpen(instrumentId -> sessions.nextOpenMillis(instrumentId, now));
        com.soliscode.market.session.ArtioMarketAcceptor acceptor =
                mock(com.soliscode.market.session.ArtioMarketAcceptor.class);

        new SessionContextRecoveryHook(noPersistence(store), store, acceptor, monitor, sessions,
                com.soliscode.market.api.VenueClock.of(java.time.Clock.fixed(now, utc)));

        assertThat(cancelled).containsExactly(1L);
        assertThat(monitor.overdueExpiryPending()).as("logons are held for it").isTrue();
        assertThat(monitor.pendingCount()).as("tomorrow's order stays").isEqualTo(1);
    }

    /// The same orders in a venue restarted mid-session: nothing is due, nothing is expired.
    @Test
    @DisplayName("restarted mid session no order is expired for a close")
    void restartedMidSessionNoOrderIsExpiredForAClose() {
        java.time.ZoneId utc = java.time.ZoneId.of("UTC");
        java.time.Instant now = java.time.Instant.parse("2026-01-05T12:00:00Z");
        OrderContextStore store = new OrderContextStore();
        store.put(gtdOrder(1L, java.time.Instant.parse("2026-01-06T00:00:00Z").toEpochMilli()));
        java.util.List<Long> cancelled = new java.util.ArrayList<>();
        @SuppressWarnings("unchecked")
        com.soliscode.market.api.Transport<com.soliscode.market.api.MatchingCommand,
                com.soliscode.market.api.MatchingEvent>[] shards = new com.soliscode.market.api.Transport[] {
                    mock(com.soliscode.market.api.Transport.class)};
        com.soliscode.market.session.GtdExpiryMonitor monitor = new com.soliscode.market.session.GtdExpiryMonitor(
                new com.soliscode.market.session.SessionDispatcher(shards, new int[] {0, 0}),
                (sessionId, instrumentId, orderId) -> {
                    cancelled.add(orderId);
                    return mock(com.soliscode.market.api.MatchingCommand.class);
                }, now::toEpochMilli);
        TradingSessions sessions = new TradingSessions(
                instrumentId -> InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults(), utc,
                () -> com.soliscode.market.api.TradingCalendar.WEEKDAYS);
        monitor.setNextOpen(instrumentId -> sessions.nextOpenMillis(instrumentId, now));

        new SessionContextRecoveryHook(noPersistence(store), store, null, monitor, sessions,
                com.soliscode.market.api.VenueClock.of(java.time.Clock.fixed(now, utc)));

        assertThat(cancelled).isEmpty();
        assertThat(monitor.overdueExpiryPending()).isFalse();
    }

    private static com.soliscode.market.session.MutableOrderContext gtdOrder(final long orderId, final long expireAt) {
        return new com.soliscode.market.session.MutableOrderContext(new com.soliscode.market.api.OrderContext(
                orderId, "ORD-" + orderId, 1, 1, 0, 0, 6, 10_000L, 100L, 0L, 0L, 1, 7, expireAt, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1");
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("persistence enabled replays context log and runs catch up")
    void persistenceEnabledReplaysContextLogAndRunsCatchUp() {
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
            // T-0182: the check sees the replayed orders, after the catch-up and before it is completed.
            int[] seen = new int[1];
            OrderContextRecovery recovery = new OrderContextRecovery(store, writer, reader, () -> {
                verify(reader).catchUp();
                seen[0] = store.openOrdersByParticipant().size();
            });
            assertThat(seen[0]).isEqualTo(2);
            verify(reader, never()).complete();

            // (a) Persistence is enabled.
            assertThat(recovery.persistenceEnabled()).isTrue();
            assertThat(recovery.catchUpResult()).isEqualTo(new CatchUpResult(0L, 0L));
            ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
            new SessionContextRecoveryHook(recovery, store, acceptor, null);
            InOrder order = inOrder(reader, acceptor);
            order.verify(reader).complete();
            order.verify(acceptor).setRecoveryComplete();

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

    @Test
    @DisplayName("T-0182: when the check of moved participants fails, the catch-up is never completed")
    void whenTheCheckFailsTheCatchUpIsNeverCompleted() {
        OrderContextStore store = new OrderContextStore();
        EventLogCatchUpReader reader = mock(EventLogCatchUpReader.class);
        when(reader.catchUp()).thenReturn(new CatchUpResult(0L, 0L));
        try (OrderContextLogWriter writer = new OrderContextLogWriter(tempDir.resolve("failed").toString())) {
            store.setLogWriter(writer);
            assertThatThrownBy(() -> new OrderContextRecovery(store, writer, reader, () -> {
                throw new IllegalStateException("moved");
            })).hasMessage("moved");
        }
        verify(reader).catchUp();
        verify(reader, never()).complete();
    }

    @Test
    @DisplayName("T-0182: a cold spare recovers as an active process does, and skips only the check")
    @SuppressWarnings("unchecked")
    void aColdSpareSkipsOnlyTheCheck() {
        for (final String mode : new String[] {"COLD_SPARE", "cold_spare", "ACTIVE"}) {
            OrderContextStore store = new OrderContextStore();
            EventLogCatchUpReader reader = mock(EventLogCatchUpReader.class);
            when(reader.catchUp()).thenReturn(new CatchUpResult(3L, 2L));
            ObjectProvider<FixEngine> engine = mock(ObjectProvider.class);
            when(engine.getObject()).thenThrow(new IllegalStateException("the check was made"));
            try (OrderContextLogWriter writer = new OrderContextLogWriter(tempDir.resolve(mode + "1").toString())) {
                writer.appendPut(ctx(7L, "ORD-7", "CLIENT1"));
                store.setLogWriter(writer);
                Supplier<OrderContextRecovery> start = () -> new SessionConfiguration().orderContextRecovery(store,
                        writer, reader, engine, mock(ObjectProvider.class), mock(SessionsProperties.class),
                        new SessionRegistry(), mode);
                if (mode.equals("ACTIVE")) {
                    assertThatThrownBy(start::get).hasMessage("the check was made");
                } else {
                    assertThat(start.get().catchUpResult()).isEqualTo(new CatchUpResult(3L, 2L));
                }
            }
            assertThat(store.size()).as("%s: replayed", mode).isEqualTo(1);
            verify(reader).catchUp();
        }
    }

    /// The first step in a process without persistence, which makes no check.
    private static OrderContextRecovery noPersistence(final OrderContextStore store) {
        return new OrderContextRecovery(store, null, null, () -> {
            throw new AssertionError("no check without persistence");
        });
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
