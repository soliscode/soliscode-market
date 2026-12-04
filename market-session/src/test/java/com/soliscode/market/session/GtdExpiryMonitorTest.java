/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("expiry follows the venue clock when it is moved")
    void expiryFollowsTheVenueClockWhenItIsMoved() throws InterruptedException {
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
    @DisplayName("a new good till date order is registered and a terminal event drops it")
    void aNewGoodTillDateOrderIsRegisteredAndATerminalEventDropsIt() {
        MutableOrderContext gtd = order(1L, 6, FAR_FUTURE);
        monitor.onEvent(event(1L, 0, 100), gtd);
        assertThat(monitor.pendingCount()).isEqualTo(1);

        monitor.onEvent(event(1L, 1, 60), gtd);
        assertThat(monitor.pendingCount()).as("a partial fill leaves it registered").isEqualTo(1);

        monitor.onEvent(event(1L, 2, 0), gtd);
        assertThat(monitor.pendingCount()).as("filled in full").isZero();
    }

    @Test
    @DisplayName("an order that is not good till date is not registered")
    void anOrderThatIsNotGoodTillDateIsNotRegistered() {
        monitor.onEvent(event(2L, 0, 100), order(2L, 0, 0L));
        monitor.onEvent(event(3L, 0, 100), order(3L, 1, 0L));

        assertThat(monitor.pendingCount()).isZero();
    }

    @Test
    @DisplayName("a cancelled rejected or expired order is dropped")
    void aCancelledRejectedOrExpiredOrderIsDropped() {
        for (final int terminal : new int[] {3, 4, 6}) {
            MutableOrderContext gtd = order(10L + terminal, 6, FAR_FUTURE);
            monitor.onEvent(event(gtd.orderId(), 0, 100), gtd);
            monitor.onEvent(event(gtd.orderId(), terminal, 0), gtd);
        }

        assertThat(monitor.pendingCount()).isZero();
    }

    @Test
    @DisplayName("a replace registers the order afresh or drops it when no longer good till date")
    void aReplaceRegistersTheOrderAfreshOrDropsItWhenNoLongerGoodTillDate() {
        monitor.onEvent(event(20L, 0, 100), order(20L, 6, FAR_FUTURE));
        monitor.onEvent(event(20L, 5, 100), order(20L, 6, FAR_FUTURE + 1_000));
        assertThat(monitor.pendingCount()).as("still one registration").isEqualTo(1);

        monitor.onEvent(event(20L, 5, 100), order(20L, 0, 0L));
        assertThat(monitor.pendingCount()).as("replaced into a day order").isZero();
    }

    @Test
    @Timeout(5)
    @DisplayName("an expiry cancel marks the order expiring until its terminal event")
    void anExpiryCancelMarksTheOrderExpiringUntilItsTerminalEvent() throws InterruptedException {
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
    @DisplayName("a refused expiry cancel is tried again while the order is still open")
    void aRefusedExpiryCancelIsTriedAgainWhileTheOrderIsStillOpen() throws InterruptedException {
        MutableOrderContext gtd = order(40L, 6, System.currentTimeMillis() + 30);
        monitor.onEvent(event(40L, 0, 100), gtd);
        assertThat(dispatchLatch.await(2, TimeUnit.SECONDS)).isTrue();

        monitor.onRefusal(40L, true, gtd);

        assertThat(monitor.isExpiring(40L)).isFalse();
        assertThat(monitor.pendingCount()).as("registered for another attempt").isEqualTo(1);
    }

    @Test
    @Timeout(5)
    @DisplayName("a refused expiry cancel for an order that is gone is not tried again")
    void aRefusedExpiryCancelForAnOrderThatIsGoneIsNotTriedAgain() throws InterruptedException {
        MutableOrderContext gtd = order(41L, 6, System.currentTimeMillis() + 30);
        monitor.onEvent(event(41L, 0, 100), gtd);
        assertThat(dispatchLatch.await(2, TimeUnit.SECONDS)).isTrue();

        monitor.onRefusal(41L, false, gtd);

        assertThat(monitor.isExpiring(41L)).isFalse();
        assertThat(monitor.pendingCount()).isZero();
    }

    // ---- T-0236: the close, and orders overdue at recovery ----

    @Test
    @DisplayName("at the close orders due before the next open are expired and later ones stay")
    void atTheCloseOrdersDueBeforeTheNextOpenAreExpiredAndLaterOnesStay() {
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
    @DisplayName("at the close an order due exactly at the next open stays")
    void atTheCloseAnOrderDueExactlyAtTheNextOpenStays() {
        GtdExpiryMonitor closing = onAClockAt(1_000L);
        closing.register(8_000L, 53L, 3, 1);

        assertThat(closing.expireDueBefore(1, 8_000L)).isZero();
        assertThat(closing.pendingCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("at the end of day reset every instruments due orders are expired")
    void atTheEndOfDayResetEveryInstrumentsDueOrdersAreExpired() {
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
    @DisplayName("an order overdue at recovery is expired by recovery not by the monitors own thread")
    void anOrderOverdueAtRecoveryIsExpiredByRecoveryNotByTheMonitorsOwnThread() {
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
    @DisplayName("orders overdue at recovery are expired at once and hold logons until confirmed")
    void ordersOverdueAtRecoveryAreExpiredAtOnceAndHoldLogonsUntilConfirmed() {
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
    @DisplayName("T-0513: forgetting drops every registered order and the logon hold: a state read back again "
            + "registers its own orders")
    void forgettingDropsEveryOrderAndTheHold() {
        GtdExpiryMonitor recovering = onAClockAt(10_000L);
        recovering.track(order(64L, 6, 4_000L));
        recovering.track(order(65L, 6, 20_000L));
        recovering.expireOverdue();
        assertThat(recovering.overdueExpiryPending()).isTrue();
        assertThat(recovering.pendingCount()).isEqualTo(1);

        recovering.forget();

        assertThat(recovering.overdueExpiryPending()).isFalse();
        assertThat(recovering.pendingCount()).isZero();
        assertThat(recovering.expireOverdue()).isZero();
    }

    @Test
    @DisplayName("T-0513: an expiry that was taken before the orders were forgotten is not queued again when "
            + "it is not sent, for a cancel and for a suspended order's end; and one taken before is not sent")
    void anExpiryTakenBeforeTheOrdersWereForgottenIsNotQueuedAgain() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        shard.closed = true;
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {shard};
        GtdExpiryMonitor[] made = new GtdExpiryMonitor[1];
        GtdExpiryMonitor forgetting = new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0, 0}),
                (sid, iid, oid) -> {
                    made[0].forget(); // the read-back starts again while this expiry is on its way
                    return new RecordingCommand(sid, iid, oid);
                }, () -> 10_000L);
        made[0] = forgetting;
        forgetting.track(order(66L, 6, 4_000L));

        assertThat(forgetting.expireOverdue()).isEqualTo(1);

        assertThat(forgetting.pendingCount()).as("not sent, and not queued again: its state was dropped").isZero();

        // Without a forget in between, an expiry that is not sent is queued again.
        GtdExpiryMonitor keeping = onAClockAt(10_000L, shard);
        keeping.track(order(67L, 6, 4_000L));
        keeping.track(suspendedOrder(68L, 4_000L));
        assertThat(keeping.expireOverdue()).isEqualTo(2);
        assertThat(keeping.pendingCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("a refused recovery expiry releases the logon hold")
    void aRefusedRecoveryExpiryReleasesTheLogonHold() {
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
    @DisplayName("with nothing overdue at recovery logons are not held")
    void withNothingOverdueAtRecoveryLogonsAreNotHeld() {
        GtdExpiryMonitor recovering = onAClockAt(10_000L);
        recovering.track(order(64L, 6, 20_000L));

        assertThat(recovering.expireOverdue()).isZero();
        assertThat(recovering.overdueExpiryPending()).isFalse();
        assertThat(dispatched).isEmpty();
    }

    // ---- T-0242: the close is the session layer's to act on; catch-up at recovery ----

    @Test
    @DisplayName("when an instrument closes its orders due before its next open are expired")
    void whenAnInstrumentClosesItsOrdersDueBeforeItsNextOpenAreExpired() {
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
    @DisplayName("without a schedule to ask a close expires nothing")
    void withoutAScheduleToAskACloseExpiresNothing() {
        GtdExpiryMonitor closing = onAClockAt(1_000L);
        closing.register(5_000L, 73L, 3, 1);

        assertThat(closing.onInstrumentClosed(1)).isZero();
        assertThat(dispatched).isEmpty();
    }

    @Test
    @DisplayName("at recovery an order whose last close was missed is expired too and holds logons")
    void atRecoveryAnOrderWhoseLastCloseWasMissedIsExpiredTooAndHoldsLogons() {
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
    @DisplayName("at recovery in an instrument that is open only overdue orders are expired")
    void atRecoveryInAnInstrumentThatIsOpenOnlyOverdueOrdersAreExpired() {
        GtdExpiryMonitor recovering = onAClockAt(10_000L);
        recovering.setNextOpen(instrumentId -> 50_000L);
        recovering.track(order(83L, 6, 30_000L));
        recovering.track(order(84L, 6, 4_000L));

        assertThat(recovering.expireAtRecovery(instrumentId -> false)).isEqualTo(1);

        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(84L);
    }

    @Test
    @DisplayName("the monitor reports when it next expires an order and what it last did")
    void theMonitorReportsWhenItNextExpiresAnOrderAndWhatItLastDid() {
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
    @DisplayName("register then expiry dispatches per order cancel")
    void registerThenExpiryDispatchesPerOrderCancel() throws InterruptedException {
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
    @DisplayName("multiple expiries dispatched in expire time order")
    void multipleExpiriesDispatchedInExpireTimeOrder() throws InterruptedException {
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
    @DisplayName("unregister removes pending entry")
    void unregisterRemovesPendingEntry() {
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
    @DisplayName("unregister unknown order id returns false")
    void unregisterUnknownOrderIdReturnsFalse() {
        boolean removed = monitor.unregister(99999L);
        assertThat(removed).isFalse();
    }

    @Test
    @Timeout(5)
    @DisplayName("register past expiry dispatches immediately")
    void registerPastExpiryDispatchesImmediately() throws InterruptedException {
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

    // ---- T-0543: a suspended good-till-date order's expiry is an end entry, not a cancel ----

    /// A monitor on a stopped clock whose shard keeps the entries it is given.
    private GtdExpiryMonitor onAClockAt(final long nowMillis, final NewOrderBlocksTest.BlockTransport shard) {
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {shard};
        return new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0, 0}),
                (sid, iid, oid) -> {
                    dispatched.add(new RecordedCommand(sid, iid, oid));
                    return new RecordingCommand(sid, iid, oid);
                }, () -> nowMillis);
    }

    private static MutableOrderContext suspendedOrder(final long orderId, final long expireAt) {
        MutableOrderContext ctx = order(orderId, 6, expireAt);
        ctx.markSuspended();
        return ctx;
    }

    @Test
    @DisplayName("T-0543: a suspended order's expiry sends one end, as expired with no ClOrdID, and no cancel")
    void aSuspendedOrdersExpirySendsOneEndAndNoCancel() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        GtdExpiryMonitor expiring = onAClockAt(10_000L, shard);
        expiring.track(suspendedOrder(70L, 4_000L));
        assertThat(expiring.pendingCount()).isEqualTo(1);

        assertThat(expiring.expireOverdue()).isEqualTo(1);
        assertThat(expiring.expireOverdue()).as("taken from the queue: not sent again").isZero();

        assertThat(shard.ends).containsExactly(new NewOrderBlocksTest.End(1, 70L, Transport.END_EXPIRED, "", 0L));
        assertThat(dispatched).as("no cancel: the engine never had the order").isEmpty();
        assertThat(shard.plain).isEmpty();
        assertThat(expiring.isExpiring(70L)).as("no confirmation is to come").isFalse();
        assertThat(expiring.pendingCount()).isZero();
        assertThat(expiring.lastDispatchOutcome()).contains("70");
    }

    @Test
    @DisplayName("T-0543: the monitor's own thread ends a suspended order at its expiry")
    @Timeout(10)
    void theMonitorsThreadEndsASuspendedOrderAtItsExpiry() throws InterruptedException {
        CountDownLatch ended = new CountDownLatch(1);
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {new InertTransport() {
            @Override
            public boolean sendSuspendedEnd(final int instrumentId, final long orderId, final int reason,
                    final CharSequence clOrdId, final long clientSequence) {
                shard.sendSuspendedEnd(instrumentId, orderId, reason, clOrdId, clientSequence);
                ended.countDown();
                return true;
            }
        }};
        GtdExpiryMonitor running = new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0}),
                (sid, iid, oid) -> {
                    dispatched.add(new RecordedCommand(sid, iid, oid));
                    return new RecordingCommand(sid, iid, oid);
                });
        Thread thread = new Thread(running, "test-gtd-suspended");
        thread.setDaemon(true);
        thread.start();
        try {
            running.track(suspendedOrder(71L, System.currentTimeMillis() + 50L));

            assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(shard.ends).containsExactly(new NewOrderBlocksTest.End(1, 71L, Transport.END_EXPIRED, "", 0L));
            assertThat(dispatched).isEmpty();
            assertThat(running.isExpiring(71L)).isFalse();
        } finally {
            running.stop();
            thread.join(1_000);
        }
    }

    @Test
    @DisplayName("T-0543: a suspended order overdue at recovery sends its end, and logons do not wait for it")
    void aSuspendedOrderOverdueAtRecoverySendsItsEndAndDoesNotHoldLogons() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        GtdExpiryMonitor recovering = onAClockAt(10_000L, shard);

        int expired = recovering.recover(List.of(suspendedOrder(72L, 4_000L), suspendedOrder(73L, 20_000L)),
                instrumentId -> false);

        assertThat(expired).isEqualTo(1);
        assertThat(recovering.expiredAtRecovery()).isEqualTo(1);
        assertThat(shard.ends).containsExactly(new NewOrderBlocksTest.End(1, 72L, Transport.END_EXPIRED, "", 0L));
        assertThat(dispatched).isEmpty();
        assertThat(recovering.overdueExpiryPending()).as("no confirmation comes for a suspended order's end")
                .isFalse();
        assertThat(recovering.pendingCount()).as("the one not yet due stays registered").isEqualTo(1);
    }

    @Test
    @DisplayName("T-0543: at recovery an overdue order that is not suspended holds logons, beside a suspended one")
    void atRecoveryOnlyTheOrderThatIsNotSuspendedHoldsLogons() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        GtdExpiryMonitor recovering = onAClockAt(10_000L, shard);
        MutableOrderContext resting = order(74L, 6, 4_000L);

        assertThat(recovering.recover(List.of(suspendedOrder(75L, 4_000L), resting), instrumentId -> false))
                .isEqualTo(2);

        assertThat(shard.ends).containsExactly(new NewOrderBlocksTest.End(1, 75L, Transport.END_EXPIRED, "", 0L));
        assertThat(dispatched).extracting(c -> c.orderId).as("the resting order gets its cancel").containsExactly(74L);
        assertThat(shard.plain).hasSize(1);
        assertThat(shard.plainSequences).as("a command that the gateway made").containsExactly(0L);
        assertThat(recovering.isExpiring(74L)).isTrue();
        assertThat(recovering.isExpiring(75L)).isFalse();
        assertThat(recovering.overdueExpiryPending()).isTrue();
        recovering.onEvent(event(74L, 3, 0), resting);
        assertThat(recovering.overdueExpiryPending()).isFalse();
    }

    @Test
    @DisplayName("T-0543: a suspended order that its client's cancel ended sends nothing at its expiry")
    void aSuspendedOrderEndedByItsClientSendsNothingAtItsExpiry() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        GtdExpiryMonitor expiring = onAClockAt(10_000L, shard);
        expiring.track(suspendedOrder(76L, 4_000L));
        expiring.track(order(77L, 6, 4_000L));

        expiring.suspendedEnded(76L);
        expiring.suspendedEnded(77L);
        assertThat(expiring.pendingCount()).as("an order that is not suspended is not dropped by it").isEqualTo(1);

        assertThat(expiring.expireOverdue()).isEqualTo(1);
        assertThat(shard.ends).isEmpty();
        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(77L);
    }

    /// The race of a client's cancel with the expiry: `recover` takes both due entries out of the
    /// queue, then dispatches them one after the other. The first order's dispatch (through the
    /// shard's stub) calls `suspendedEnded` for the second, as the order-entry thread would between
    /// the monitor's take and its dispatch.
    @Test
    @DisplayName("T-0543: an expiry already taken for dispatch is sent as the suspended order's end, never as a "
            + "cancel, though its client's cancel ends the order between the take and the dispatch")
    void anExpiryAlreadyTakenIsSentAsAnEndThoughTheOrderIsEndedMeanwhile() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        GtdExpiryMonitor[] racing = new GtdExpiryMonitor[1];
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {new InertTransport() {
            @Override
            public boolean sendSuspendedEnd(final int instrumentId, final long orderId, final int reason,
                    final CharSequence clOrdId, final long clientSequence) {
                if (orderId == 80L) {
                    racing[0].suspendedEnded(81L); // the client's cancel of 81, after 81's expiry was taken
                }
                return shard.sendSuspendedEnd(instrumentId, orderId, reason, clOrdId, clientSequence);
            }

            @Override
            public boolean send(final MatchingCommand command, final long clientSequence) {
                return shard.send(command, clientSequence);
            }
        }};
        racing[0] = new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0}), (sid, iid, oid) -> {
            dispatched.add(new RecordedCommand(sid, iid, oid));
            return new RecordingCommand(sid, iid, oid);
        }, () -> 10_000L);

        int expired = racing[0].recover(List.of(suspendedOrder(80L, 4_000L), suspendedOrder(81L, 5_000L)),
                instrumentId -> false);

        assertThat(expired).isEqualTo(2);
        assertThat(shard.ends).as("80 first, by its expiry; 81 still as a suspended order's end").containsExactly(
                new NewOrderBlocksTest.End(1, 80L, Transport.END_EXPIRED, "", 0L),
                new NewOrderBlocksTest.End(1, 81L, Transport.END_EXPIRED, "", 0L));
        assertThat(dispatched).as("no cancel command for either: the engine never had them").isEmpty();
        assertThat(shard.plain).isEmpty();
        assertThat(racing[0].isExpiring(81L)).isFalse();
        assertThat(racing[0].overdueExpiryPending()).isFalse();
        assertThat(racing[0].pendingCount()).isZero();
    }

    @Test
    @DisplayName("T-0543: a suspended order's end not taken by the shard is still its end after its client ended it")
    void aRequeuedEndStaysASuspendedOrdersEnd() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        GtdExpiryMonitor expiring = onAClockAt(10_000L, shard);
        expiring.track(suspendedOrder(82L, 4_000L));
        shard.closed = true;
        assertThat(expiring.expireOverdue()).isEqualTo(1);
        assertThat(expiring.pendingCount()).as("requeued, as a suspended order's").isEqualTo(1);

        expiring.suspendedEnded(82L);

        assertThat(expiring.pendingCount()).as("its client ended it: the requeued expiry is dropped").isZero();
        shard.closed = false;
        assertThat(expiring.expireOverdue()).isZero();
        assertThat(shard.ends).isEmpty();
        assertThat(dispatched).isEmpty();
    }

    @Test
    @DisplayName("T-0543: a suspended order's end that the shard does not take is sent again at the next sweep")
    void aSuspendedOrdersEndThatIsNotTakenIsSentAgain() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        GtdExpiryMonitor expiring = onAClockAt(10_000L, shard);
        expiring.track(suspendedOrder(78L, 4_000L));
        shard.closed = true;

        assertThat(expiring.expireOverdue()).isEqualTo(1);
        assertThat(shard.ends).isEmpty();
        assertThat(expiring.pendingCount()).as("requeued").isEqualTo(1);
        assertThat(expiring.lastDispatchOutcome()).startsWith("failed");

        shard.closed = false;
        assertThat(expiring.expireOverdue()).isEqualTo(1);
        assertThat(shard.ends).as("still an end, not a cancel")
                .containsExactly(new NewOrderBlocksTest.End(1, 78L, Transport.END_EXPIRED, "", 0L));
        assertThat(dispatched).isEmpty();
    }

    @Test
    @DisplayName("T-0543: an order tracked again as not suspended gets a cancel at its expiry")
    void anOrderTrackedAgainAsNotSuspendedGetsACancel() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        GtdExpiryMonitor expiring = onAClockAt(10_000L, shard);
        expiring.track(suspendedOrder(79L, 4_000L));
        expiring.track(order(79L, 6, 4_000L));

        assertThat(expiring.expireOverdue()).isEqualTo(1);

        assertThat(shard.ends).isEmpty();
        assertThat(dispatched).extracting(c -> c.orderId).containsExactly(79L);
        assertThat(expiring.isExpiring(79L)).isTrue();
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
    private static class InertTransport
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
