package com.soliscode.market.session;

import java.util.PriorityQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.VenueClock;

/// Dedicated low-priority thread that monitors GTD order expiry times and synthesizes
/// `Cancel` commands for expired orders.
///
/// Session thread calls `.register` when a GTD order is accepted. Monitor thread sleeps
/// until the next `expireAt` time, then dispatches a synthetic Cancel command.
///
/// Thread lifecycle: started after recovery is complete; stopped before session threads finish
/// during graceful shutdown.
public final class GtdExpiryMonitor implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(GtdExpiryMonitor.class);
    /// The longest the monitor sleeps before looking at the clock and the queue again.
    private static final long MAX_PARK_NANOS = 250_000_000L;

    private final PriorityQueue<GtdEntry> expiryQueue = new PriorityQueue<>();
    private final SessionDispatcher sessionDispatcher;
    private final GtdCancelCommandFactory cancelCommandFactory;
    private final LongSupplier clock;
    /// T-0218: converts a wait in venue time to real time.
    private final VenueClock venueClock;
    private volatile boolean running = true;

    /// Lock object used by session thread to notify the monitor after registration.
    private final Object lock = new Object();

    /// Creates a monitor with the system clock.
    ///
    /// @param sessionDispatcherArg target dispatcher for synthetic Cancel commands
    /// @param cancelCommandFactoryArg factory for building Cancel commands
    public GtdExpiryMonitor(
            final SessionDispatcher sessionDispatcherArg,
            final GtdCancelCommandFactory cancelCommandFactoryArg) {
        this(sessionDispatcherArg, cancelCommandFactoryArg, VenueClock.SYSTEM);
    }

    /// Creates a monitor on the venue clock (T-0218): an order expires when the venue clock
    /// reaches its expiry time, however fast that clock runs.
    ///
    /// @param sessionDispatcherArg target dispatcher
    /// @param cancelCommandFactoryArg per-order Cancel factory
    /// @param venueClockArg the venue clock
    public GtdExpiryMonitor(
            final SessionDispatcher sessionDispatcherArg,
            final GtdCancelCommandFactory cancelCommandFactoryArg,
            final VenueClock venueClockArg) {
        this.sessionDispatcher = sessionDispatcherArg;
        this.cancelCommandFactory = cancelCommandFactoryArg;
        this.clock = venueClockArg::millis;
        this.venueClock = venueClockArg;
    }

    /// Test-friendly constructor that accepts an injectable clock.
    ///
    /// @param sessionDispatcherArg target dispatcher
    /// @param cancelCommandFactoryArg per-order Cancel factory
    /// @param clockArg source of "current epoch ms" for the monitor
    public GtdExpiryMonitor(
            final SessionDispatcher sessionDispatcherArg,
            final GtdCancelCommandFactory cancelCommandFactoryArg,
            final LongSupplier clockArg) {
        this.sessionDispatcher = sessionDispatcherArg;
        this.cancelCommandFactory = cancelCommandFactoryArg;
        this.clock = clockArg;
        this.venueClock = VenueClock.SYSTEM;
    }

    /// For tests: returns the number of entries currently scheduled for expiry.
    ///
    /// @return the pending entry count
    public int pendingCount() {
        synchronized (lock) {
            return expiryQueue.size();
        }
    }

    /// Removes a previously registered GTD entry by orderId. Called when the
    /// order is cancelled or fully filled before its expiry time so the monitor
    /// does not later dispatch a redundant cancel.
    ///
    /// @param orderId the order id to remove
    ///
    /// @return `true` if an entry was removed
    public boolean unregister(final long orderId) {
        synchronized (lock) {
            boolean removed = expiryQueue.removeIf(e -> e.orderId() == orderId);
            if (removed) {
                lock.notifyAll();
            }
            return removed;
        }
    }

    /// Registers a GTD order for expiry monitoring.
    /// Called from the session thread (T1).
    ///
    /// @param expireAt epoch-ms expiry time
    /// @param orderId order identity
    /// @param sessionId session that owns the order
    /// @param instrumentId instrument for routing the synthetic cancel
    public void register(final long expireAt, final long orderId, final int sessionId, final int instrumentId) {
        synchronized (lock) {
            expiryQueue.add(new GtdEntry(expireAt, orderId, sessionId, instrumentId));
            lock.notifyAll();
        }
    }

    @Override
    @SuppressWarnings("ThreadPriorityCheck") // intentional: GTD expiry is best-effort background work
    public void run() {
        Thread.currentThread().setPriority(Thread.MIN_PRIORITY);
        while (running) {
            long sleepUntil;
            GtdEntry next;
            synchronized (lock) {
                next = expiryQueue.peek();
                if (next == null) {
                    try {
                        lock.wait(1_000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                sleepUntil = next.expireAt();
            }

            long nowMs = clock.getAsLong();
            if (sleepUntil > nowMs) {
                // The wait is in venue time; a venue second need not be a real one (T-0218). Capped
                // so that a moved clock, or an order registered with an earlier expiry, is noticed.
                long sleepNanos = venueClock.toRealNanos((sleepUntil - nowMs) * 1_000_000L);
                LockSupport.parkNanos(Math.min(sleepNanos, MAX_PARK_NANOS));
            }

            // Drain all expired entries
            long now = clock.getAsLong();
            synchronized (lock) {
                while (!expiryQueue.isEmpty() && expiryQueue.peek().expireAt()
                    <= now) {
                    GtdEntry expired = expiryQueue.poll();
                    dispatchExpiry(expired);
                }
            }
        }
    }

    /// Signals the monitor thread to stop.
    public void stop() {
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    // --- private helpers ---

    private void dispatchExpiry(final GtdEntry entry) {
        try {
            MatchingCommand cancelCmd = cancelCommandFactory.buildCancel(
                    entry.sessionId(), entry.instrumentId(), entry.orderId());
            if (!sessionDispatcher.dispatch(cancelCmd)) {
                // T-0150: re-queue so the next sweep retries instead of the
                // order silently never expiring.
                log.error("GTD expiry dispatch FAILED (queue full): orderId={} — requeued",
                        entry.orderId());
                expiryQueue.add(entry);
                return;
            }
            log.info("GTD expiry dispatched: orderId={} sessionId={}",
                    entry.orderId(), entry.sessionId());
        } catch (Exception e) {
            log.error("Failed to dispatch GTD expiry for orderId={}", entry.orderId(), e);
        }
    }

    /// GTD expiry entry sorted by expireAt time (ascending).
    private record GtdEntry(long expireAt, long orderId, int sessionId, int instrumentId)
            implements Comparable<GtdEntry> {
        @Override
        public int compareTo(final GtdEntry other) {
            return Long.compare(this.expireAt, other.expireAt);
        }
    }

    /// Factory for building a per-order `Cancel` command without importing
    /// `market-transport`. Implemented in `market-app` via lambda.
    @FunctionalInterface
    public interface GtdCancelCommandFactory {
        /// Builds a Cancel `MatchingCommand` for the expired GTD order.
        ///
        /// @param sessionId the session that owns the order
        /// @param instrumentId the instrument for routing
        /// @param orderId the order to cancel
        /// @return the Cancel matching command
        MatchingCommand buildCancel(int sessionId, int instrumentId, long orderId);
    }
}
