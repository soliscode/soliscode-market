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
