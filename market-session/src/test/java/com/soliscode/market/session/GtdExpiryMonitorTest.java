package com.soliscode.market.session;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for `GtdExpiryMonitor`.
///
/// Verifies that registered GTD entries are dispatched as per-order
/// `Cancel` commands when their expiry time is reached, that
/// unregistration removes pending entries, and that multiple expiries
/// fire in expiry-time order.
///
/// The monitor's clock is injected so the tests do not depend on wall
/// clock time. We use a real (very short) wall-clock delay to drive the
/// monitor's wait/notify loop, but synchronization is handled by a
/// `CountDownLatch` so the tests do not poll with sleeps.
@Tag("unit")
class GtdExpiryMonitorTest {

    private static final long FAR_FUTURE = 4_000_000_000_000L;

    private List<RecordedCommand> dispatched;
    private CountDownLatch dispatchLatch;
    private GtdExpiryMonitor monitor;
    private Thread monitorThread;

    @BeforeEach
    void setUp() {
        dispatched = new CopyOnWriteArrayList<>();
        dispatchLatch = new CountDownLatch(1);

        @SuppressWarnings("unchecked")
        Transport<MatchingCommand,
                MatchingEvent>[] shards =
                        new Transport[] { new InertTransport() };
        SessionDispatcher dispatcher = new SessionDispatcher(shards, new int[]{0, 0});

        GtdExpiryMonitor.GtdCancelCommandFactory factory = (sid, iid, oid) -> {
            dispatched.add(new RecordedCommand(sid, iid, oid));
            dispatchLatch.countDown();
            return new RecordingCommand(sid, iid, oid);
        };

        monitor = new GtdExpiryMonitor(dispatcher, factory);
        monitorThread = new Thread(monitor, "test-gtd-monitor");
        monitorThread.setDaemon(true);
        monitorThread.start();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        monitor.stop();
        monitorThread.join(1_000);
    }

    /// T-0218: expiry follows the venue clock. An order good for another venue day does not
    /// expire while the clock stands still, and expires at once when the clock is moved past it.
    @Test
    @Timeout(10)
    void expiryFollowsTheVenueClock_whenItIsMoved() throws InterruptedException {
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {new InertTransport()};
        List<RecordedCommand> expired = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);
        java.time.Instant start = java.time.Instant.parse("2026-01-05T12:00:00Z");
        com.soliscode.market.api.ScaledVenueClock clock = new com.soliscode.market.api.ScaledVenueClock(
                start, java.time.Instant.ofEpochMilli(System.currentTimeMillis()), 0.0);
        GtdExpiryMonitor onVenueClock = new GtdExpiryMonitor(
                new SessionDispatcher(shards, new int[] {0, 0}),
                (sid, iid, oid) -> {
                    expired.add(new RecordedCommand(sid, iid, oid));
                    latch.countDown();
                    return new RecordingCommand(sid, iid, oid);
                }, clock);
        Thread thread = new Thread(onVenueClock, "test-gtd-venue-clock");
        thread.setDaemon(true);
        thread.start();
        try {
            onVenueClock.register(start.plusSeconds(86_400).toEpochMilli(), 777L, 3, 1);
            assertThat(latch.await(400, TimeUnit.MILLISECONDS)).as("a day away on a stopped clock").isFalse();

            clock.advance(java.time.Duration.ofHours(25));

            assertThat(latch.await(3, TimeUnit.SECONDS)).as("expired once the clock passed it").isTrue();
            assertThat(expired).hasSize(1);
            assertThat(expired.get(0).orderId).isEqualTo(777L);
        } finally {
            onVenueClock.stop();
            thread.join(1_000);
        }
    }

    // ---- T-0230: the monitor follows each order's events ----

    @Test
    void aNewGoodTillDateOrder_isRegistered_andATerminalEventDropsIt() {
        MutableOrderContext gtd = order(1L, 6, FAR_FUTURE);
        monitor.onEvent(event(1L, 0, 100), gtd);
        assertThat(monitor.pendingCount()).isEqualTo(1);

        monitor.onEvent(event(1L, 1, 60), gtd);
        assertThat(monitor.pendingCount()).as("a partial fill leaves it registered").isEqualTo(1);

        monitor.onEvent(event(1L, 2, 0), gtd);
        assertThat(monitor.pendingCount()).as("filled in full").isZero();
    }

    @Test
    void anOrderThatIsNotGoodTillDate_isNotRegistered() {
        monitor.onEvent(event(2L, 0, 100), order(2L, 0, 0L));
        monitor.onEvent(event(3L, 0, 100), order(3L, 1, 0L));

        assertThat(monitor.pendingCount()).isZero();
    }

    @Test
    void aCancelledRejectedOrExpiredOrder_isDropped() {
        for (int terminal : new int[] {3, 4, 6}) {
            MutableOrderContext gtd = order(10L + terminal, 6, FAR_FUTURE);
            monitor.onEvent(event(gtd.orderId(), 0, 100), gtd);
            monitor.onEvent(event(gtd.orderId(), terminal, 0), gtd);
        }

        assertThat(monitor.pendingCount()).isZero();
    }

    @Test
    void aReplace_registersTheOrderAfresh_orDropsItWhenNoLongerGoodTillDate() {
        monitor.onEvent(event(20L, 0, 100), order(20L, 6, FAR_FUTURE));
        monitor.onEvent(event(20L, 5, 100), order(20L, 6, FAR_FUTURE + 1_000));
        assertThat(monitor.pendingCount()).as("still one registration").isEqualTo(1);

        monitor.onEvent(event(20L, 5, 100), order(20L, 0, 0L));
        assertThat(monitor.pendingCount()).as("replaced into a day order").isZero();
    }

    @Test
    @Timeout(5)
    void anExpiryCancel_marksTheOrderExpiring_untilItsTerminalEvent() throws InterruptedException {
        MutableOrderContext gtd = order(30L, 6, System.currentTimeMillis() + 30);
        monitor.onEvent(event(30L, 0, 100), gtd);
        assertThat(monitor.isExpiring(30L)).isFalse();

        assertThat(dispatchLatch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(monitor.isExpiring(30L)).as("the cancel was sent by the monitor").isTrue();

        monitor.onEvent(event(30L, 3, 0), gtd);
        assertThat(monitor.isExpiring(30L)).isFalse();
    }

    @Test
    @Timeout(5)
    void aRefusedExpiryCancel_isTriedAgain_whileTheOrderIsStillOpen() throws InterruptedException {
        MutableOrderContext gtd = order(40L, 6, System.currentTimeMillis() + 30);
        monitor.onEvent(event(40L, 0, 100), gtd);
        assertThat(dispatchLatch.await(2, TimeUnit.SECONDS)).isTrue();

        monitor.onRefusal(40L, true, gtd);

        assertThat(monitor.isExpiring(40L)).isFalse();
        assertThat(monitor.pendingCount()).as("registered for another attempt").isEqualTo(1);
    }

    @Test
    @Timeout(5)
    void aRefusedExpiryCancel_forAnOrderThatIsGone_isNotTriedAgain() throws InterruptedException {
        MutableOrderContext gtd = order(41L, 6, System.currentTimeMillis() + 30);
        monitor.onEvent(event(41L, 0, 100), gtd);
        assertThat(dispatchLatch.await(2, TimeUnit.SECONDS)).isTrue();

        monitor.onRefusal(41L, false, gtd);

        assertThat(monitor.isExpiring(41L)).isFalse();
        assertThat(monitor.pendingCount()).isZero();
    }

    // ---- T-0236: the close, and orders overdue at recovery ----

    @Test
    void atTheClose_ordersDueBeforeTheNextOpen_areExpired_andLaterOnesStay() {
        GtdExpiryMonitor closing = onAClockAt(1_000L);
        closing.register(5_000L, 50L, 3, 1);   // due before the next open
        closing.register(9_000L, 51L, 3, 1);   // due after it
        closing.register(5_000L, 52L, 3, 2);   // another instrument

        assertThat(closing.expireDueBefore(1, 8_000L)).isEqualTo(1);

        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(50L);
        assertThat(closing.isExpiring(50L)).as("reported as Expired when confirmed").isTrue();
        assertThat(closing.pendingCount()).isEqualTo(2);
        assertThat(closing.overdueExpiryPending()).as("a close does not hold logons").isFalse();
    }

    @Test
    void atTheClose_anOrderDueExactlyAtTheNextOpen_stays() {
        GtdExpiryMonitor closing = onAClockAt(1_000L);
        closing.register(8_000L, 53L, 3, 1);

        assertThat(closing.expireDueBefore(1, 8_000L)).isZero();
        assertThat(closing.pendingCount()).isEqualTo(1);
    }

    @Test
    void atTheEndOfDayReset_everyInstrumentsDueOrders_areExpired() {
        GtdExpiryMonitor closing = onAClockAt(1_000L);
        closing.register(5_000L, 54L, 3, 1);
        closing.register(6_000L, 55L, 3, 2);

        assertThat(closing.expireDueBefore(-1, 8_000L)).isEqualTo(2);
        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(54L, 55L);
    }

    /// T-0251 (F-009 Rule P-20): at recovery the monitor's own thread is already running. An
    /// overdue order must be expired by recovery, which holds logons for it, and not by that
    /// thread between the order's registration and recovery's look for overdue ones.
    ///
    /// The window is held open here: after the overdue order has been registered, the list of
    /// recovered orders takes a quarter of a second to say it has no more, far longer than the
    /// monitor's thread needs to wake and take a due order. It must not get it.
    @Test
    void anOrderOverdueAtRecovery_isExpiredByRecovery_notByTheMonitorsOwnThread() {
        List<String> dispatchedOn = new CopyOnWriteArrayList<>();
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {new InertTransport()};
        GtdExpiryMonitor recovering = new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0, 0}),
                (sid, iid, oid) -> {
                    dispatchedOn.add(Thread.currentThread().getName());
                    return new RecordingCommand(sid, iid, oid);
                }, () -> 10_000L);
        MutableOrderContext overdue = order(70L, 6, 4_000L);
        Iterable<MutableOrderContext> slowToEnd = () -> new java.util.Iterator<>() {
            private boolean given;

            @Override
            public boolean hasNext() {
                if (given) {
                    java.util.concurrent.locks.LockSupport.parkNanos(250_000_000L);
                }
                return !given;
            }

            @Override
            public MutableOrderContext next() {
                given = true;
                return overdue;
            }
        };
        recovering.start();
        try {
            int expired = recovering.recover(slowToEnd, instrumentId -> false);

            assertThat(expired).as("expired by recovery").isEqualTo(1);
            assertThat(recovering.overdueExpiryPending()).as("logons are held").isTrue();
            assertThat(recovering.expiredAtRecovery()).isEqualTo(1);
            assertThat(dispatchedOn).as("sent once, by recovery's thread")
                    .containsExactly(Thread.currentThread().getName());
        } finally {
            recovering.stop();
        }
    }

    @Test
    void ordersOverdueAtRecovery_areExpiredAtOnce_andHoldLogonsUntilConfirmed() {
        GtdExpiryMonitor recovering = onAClockAt(10_000L);
        MutableOrderContext overdue = order(60L, 6, 4_000L);
        recovering.track(overdue);
        recovering.track(order(61L, 6, 20_000L));
        assertThat(recovering.overdueExpiryPending()).isFalse();

        assertThat(recovering.expireOverdue()).isEqualTo(1);
        assertThat(recovering.expiredAtRecovery()).isEqualTo(1);

        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(60L);
        assertThat(recovering.overdueExpiryPending()).isTrue();
        assertThat(recovering.pendingCount()).as("the order not yet due stays registered").isEqualTo(1);

        recovering.onEvent(event(60L, 3, 0), overdue);
        assertThat(recovering.overdueExpiryPending()).as("confirmed: logons may be taken").isFalse();
    }

    @Test
    void aRefusedRecoveryExpiry_releasesTheLogonHold() {
        GtdExpiryMonitor recovering = onAClockAt(10_000L);
        MutableOrderContext gone = order(62L, 6, 4_000L);
        MutableOrderContext frozen = order(63L, 6, 4_000L);
        recovering.track(gone);
        recovering.track(frozen);
        recovering.expireOverdue();

        recovering.onRefusal(62L, false, gone);
        assertThat(recovering.overdueExpiryPending()).isTrue();
        recovering.onRefusal(63L, true, frozen);

        assertThat(recovering.overdueExpiryPending()).isFalse();
        assertThat(recovering.pendingCount()).as("the order still open is tried again").isEqualTo(1);
    }

    @Test
    void withNothingOverdueAtRecovery_logonsAreNotHeld() {
        GtdExpiryMonitor recovering = onAClockAt(10_000L);
        recovering.track(order(64L, 6, 20_000L));

        assertThat(recovering.expireOverdue()).isZero();
        assertThat(recovering.overdueExpiryPending()).isFalse();
        assertThat(dispatched).isEmpty();
    }

    // ---- T-0242: the close is the session layer's to act on; catch-up at recovery ----

    @Test
    void whenAnInstrumentCloses_itsOrdersDueBeforeItsNextOpen_areExpired() {
        GtdExpiryMonitor closing = onAClockAt(1_000L);
        closing.setNextOpen(instrumentId -> instrumentId == 1 ? 8_000L : 3_000L);
        closing.register(5_000L, 70L, 3, 1);   // due before instrument 1's next open
        closing.register(9_000L, 71L, 3, 1);   // due after it
        closing.register(5_000L, 72L, 3, 2);   // instrument 2 opens at 3 000: not due before that

        assertThat(closing.onInstrumentClosed(1)).isEqualTo(1);
        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(70L);

        assertThat(closing.onInstrumentClosed(2)).isZero();
        assertThat(closing.pendingCount()).isEqualTo(2);
    }

    @Test
    void withoutAScheduleToAsk_aCloseExpiresNothing() {
        GtdExpiryMonitor closing = onAClockAt(1_000L);
        closing.register(5_000L, 73L, 3, 1);

        assertThat(closing.onInstrumentClosed(1)).isZero();
        assertThat(dispatched).isEmpty();
    }

    @Test
    void atRecovery_anOrderWhoseLastCloseWasMissed_isExpiredToo_andHoldsLogons() {
        GtdExpiryMonitor recovering = onAClockAt(10_000L);
        recovering.setNextOpen(instrumentId -> 50_000L);
        MutableOrderContext missedClose = order(80L, 6, 30_000L);   // not overdue, but due before the next open
        recovering.track(missedClose);
        recovering.track(order(81L, 6, 60_000L));                   // due after the next open
        recovering.track(order(82L, 6, 4_000L));                    // overdue

        // Instrument 1 is closed now: its close happened while the venue was down.
        assertThat(recovering.expireAtRecovery(instrumentId -> true)).isEqualTo(2);

        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(82L, 80L);
        assertThat(recovering.overdueExpiryPending()).isTrue();
        assertThat(recovering.pendingCount()).isEqualTo(1);
        recovering.onEvent(event(80L, 3, 0), missedClose);
        assertThat(recovering.overdueExpiryPending()).as("one of the two is still unanswered").isTrue();
    }

    @Test
    void atRecovery_inAnInstrumentThatIsOpen_onlyOverdueOrdersAreExpired() {
        GtdExpiryMonitor recovering = onAClockAt(10_000L);
        recovering.setNextOpen(instrumentId -> 50_000L);
        recovering.track(order(83L, 6, 30_000L));
        recovering.track(order(84L, 6, 4_000L));

        assertThat(recovering.expireAtRecovery(instrumentId -> false)).isEqualTo(1);

        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(84L);
    }

    @Test
    void theMonitorReports_whenItNextExpiresAnOrder_andWhatItLastDid() {
        GtdExpiryMonitor reporting = onAClockAt(10_000L);
        assertThat(reporting.nextExpiryMillis()).isEqualTo(-1L);
        assertThat(reporting.lastDispatchMillis()).isEqualTo(-1L);

        reporting.register(40_000L, 90L, 3, 1);
        reporting.register(20_000L, 91L, 3, 1);
        assertThat(reporting.nextExpiryMillis()).as("the earliest expiry").isEqualTo(20_000L);

        reporting.expireDueBefore(1, 30_000L);
        assertThat(reporting.lastDispatchMillis()).isEqualTo(10_000L);
        assertThat(reporting.lastDispatchOutcome()).isEqualTo("expiry of order 91 sent");
        assertThat(reporting.nextExpiryMillis()).isEqualTo(40_000L);
    }

    /// A monitor that is not running, on a clock standing at `nowMillis`.
    private GtdExpiryMonitor onAClockAt(final long nowMillis) {
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {new InertTransport()};
        return new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0, 0}),
                (sid, iid, oid) -> {
                    dispatched.add(new RecordedCommand(sid, iid, oid));
                    return new RecordingCommand(sid, iid, oid);
                }, () -> nowMillis);
    }

    private static MutableOrderContext order(final long orderId, final int timeInForce, final long expireAt) {
        return new MutableOrderContext(new com.soliscode.market.api.OrderContext(
                orderId, "ORD-" + orderId, 1, 1, 0, 0, timeInForce, 10_000L, 100L, 0L, 0L, 1, 7, expireAt, 0L,
                null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1");
    }

    private static MatchingEvent event(final long orderId, final int execType, final long leaves) {
        return new MatchingEvent() {
            @Override public int eventType()            { return 1; }
            @Override public long orderId()             { return orderId; }
            @Override public int execType()             { return execType; }
            @Override public long fillPrice()           { return 0L; }
            @Override public long fillQuantity()        { return 0L; }
            @Override public long leavesQuantity()      { return leaves; }
            @Override public long cumulativeQuantity()  { return 0L; }
            @Override public long eventSeqNo()          { return 0L; }
            @Override public long receiptTimestampNs()  { return 0L; }
            @Override public long executionTimestampNs(){ return 0L; }
            @Override public String clOrdId()           { return ""; }
        };
    }

    @Test
    @Timeout(5)
    void register_thenExpiry_dispatchesPerOrderCancel() throws InterruptedException {
        long expireAt = System.currentTimeMillis() + 50;
        monitor.register(expireAt, 12345L, 7, 1);

        assertThat(dispatchLatch.await(2, TimeUnit.SECONDS))
                .as("dispatch should fire within 2 seconds")
                .isTrue();
        assertThat(dispatched).hasSize(1);
        RecordedCommand cmd = dispatched.get(0);
        assertThat(cmd.orderId).isEqualTo(12345L);
        assertThat(cmd.sessionId).isEqualTo(7);
        assertThat(cmd.instrumentId).isEqualTo(1);
    }

    @Test
    @Timeout(5)
    void multipleExpiries_dispatchedInExpireTimeOrder() throws InterruptedException {
        // Use a 3-count latch — replace shared latch
        CountDownLatch threeFires = new CountDownLatch(3);
        monitor.stop();
        monitorThread.join();

        @SuppressWarnings("unchecked")
        Transport<MatchingCommand,
                MatchingEvent>[] shards =
                        new Transport[] { new InertTransport() };
        SessionDispatcher dispatcher = new SessionDispatcher(shards, new int[]{0, 0});

        dispatched.clear();
        GtdExpiryMonitor.GtdCancelCommandFactory factory = (sid, iid, oid) -> {
            dispatched.add(new RecordedCommand(sid, iid, oid));
            threeFires.countDown();
            return new RecordingCommand(sid, iid, oid);
        };
        GtdExpiryMonitor m2 = new GtdExpiryMonitor(dispatcher, factory);
        Thread t2 = new Thread(m2, "test-gtd-monitor-2");
        t2.setDaemon(true);
        t2.start();
        try {
            long now = System.currentTimeMillis();
            // Intentionally register out of order
            m2.register(now + 200, 100L, 7, 1);
            m2.register(now + 50, 101L, 7, 1);
            m2.register(now + 120, 102L, 7, 1);

            assertThat(threeFires.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatched).hasSize(3);
            // Expected order by expireAt: 101 (now+50), 102 (now+120), 100 (now+200)
            assertThat(dispatched.get(0).orderId).isEqualTo(101L);
            assertThat(dispatched.get(1).orderId).isEqualTo(102L);
            assertThat(dispatched.get(2).orderId).isEqualTo(100L);
        } finally {
            m2.stop();
            t2.join(1_000);
        }
    }

    @Test
    @Timeout(5)
    void unregister_removesPendingEntry() {
        // far in the future
        long expireAt = System.currentTimeMillis() + 60_000;
        monitor.register(expireAt, 555L, 7, 1);
        assertThat(monitor.pendingCount()).isEqualTo(1);

        boolean removed = monitor.unregister(555L);
        assertThat(removed).isTrue();
        assertThat(monitor.pendingCount()).isEqualTo(0);
    }

    @Test
    @Timeout(5)
    void unregister_unknownOrderId_returnsFalse() {
        boolean removed = monitor.unregister(99999L);
        assertThat(removed).isFalse();
    }

    @Test
    @Timeout(5)
    void registerPastExpiry_dispatchesImmediately() throws InterruptedException {
        long pastExpire = System.currentTimeMillis() - 1_000;
        monitor.register(pastExpire, 42L, 7, 1);

        assertThat(dispatchLatch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(dispatched).hasSize(1);
        assertThat(dispatched.get(0).orderId).isEqualTo(42L);
    }

    /// Captured per-order cancel commands.
    private static final class RecordedCommand {
        private final int sessionId;
        private final int instrumentId;
        private final long orderId;

        RecordedCommand(final int sessionIdArg, final int instrumentIdArg, final long orderIdArg) {
            this.sessionId = sessionIdArg;
            this.instrumentId = instrumentIdArg;
            this.orderId = orderIdArg;
        }
    }

    /// Marker command type for the test recording factory.
    private record RecordingCommand(int sessionId, int instrumentId, long orderId)
            implements MatchingCommand {
        @Override public int commandType() {
            return 2;
        }
        @Override public long stopPrice() {
            return 0;
        }
        @Override public int side() {
            return 0;
        }
        @Override public int orderType() {
            return 0;
        }
        @Override public int accountId() {
            return 0;
        }
        @Override public int firmId() {
            return 0;
        }
        @Override public long price() {
            return 0;
        }
        @Override public long quantity() {
            return 0;
        }
        @Override public long displayQuantity() {
            return 0;
        }
        @Override public long minQuantity() {
            return 0;
        }
        @Override public long receiptTimestampNs() {
            return 0;
        }
        @Override public String clOrdId() {
            return "";
        }
    }

    /// No-op transport so SessionDispatcher.dispatch is a no-op.
    private static final class InertTransport
            implements Transport<MatchingCommand,
                    MatchingEvent> {
        @Override
        public boolean send(final MatchingCommand command) {
            return true;
        }
        @Override
        public @Nullable MatchingEvent poll() {
            return null;
        }
        @Override
        public int drain(final Consumer<MatchingEvent> handler,
                final int limit) {
            return 0;
        }
        @Override
        public void close() {
        }
    }
}
