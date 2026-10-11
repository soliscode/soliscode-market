package com.soliscode.market.session;

import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TimeInForce;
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
    /// How long after a refused expiry cancel the monitor tries again, in venue milliseconds.
    private static final long RETRY_MILLIS = 1_000L;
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

    /// T-0230: orders whose expiry cancel has been dispatched and not yet answered. The cancel's
    /// confirmation is reported to the participant as an expiry, not a cancellation.
    private final Set<Long> expiring = ConcurrentHashMap.newKeySet();
    private volatile @Nullable Thread thread;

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

    /// T-0230: starts the monitor on its own daemon thread. (The monitor was created but never
    /// run, so no good-till-date order ever expired.) Does nothing if already started.
    public synchronized void start() {
        if (thread != null) {
            return;
        }
        Thread monitor = new Thread(this, "gtd-expiry-monitor");
        monitor.setDaemon(true);
        thread = monitor;
        monitor.start();
        log.info("GTD expiry monitor started: {} order(s) registered", pendingCount());
    }

    /// T-0230: follows an order through its events, on the thread that delivers them.
    ///
    ///   - `New`: a good-till-date order is registered for expiry.
    ///   - `Replace`: the order is registered afresh from its context, which now holds the
    ///     replacement's time in force and expiry (or dropped, if it is no longer good-till-date).
    ///   - Filled in full, cancelled, rejected or expired: the order is dropped.
    ///
    /// @param event an order event from the matching engine (not a refusal)
    /// @param ctx the order's context, or `null` if the session no longer has one
    public void onEvent(final MatchingEvent event, final @Nullable MutableOrderContext ctx) {
        int execType = event.execType();
        long orderId = event.orderId();
        if (execType == ExecType.NEW.wireValue() || execType == ExecType.REPLACE.wireValue()) {
            if (execType == ExecType.REPLACE.wireValue()) {
                unregister(orderId);
            }
            if (ctx != null) {
                track(ctx);
            }
        } else if (execType == ExecType.CANCELLED.wireValue() || execType == ExecType.REJECTED.wireValue()
                || execType == ExecType.EXPIRED.wireValue()
                || (execType == ExecType.FILL.wireValue() && event.leavesQuantity() == 0)) {
            unregister(orderId);
            expiring.remove(orderId);
        }
    }

    /// T-0230: registers an order for expiry if it is good-till-date with an expiry time. Used
    /// for an accepted order and, after a session-layer restart, for each order still open.
    ///
    /// @param ctx the order's context
    public void track(final MutableOrderContext ctx) {
        if (ctx.timeInForce() == TimeInForce.GTD.wireValue() && ctx.gtdExpireAt() > 0) {
            unregister(ctx.orderId());
            register(ctx.gtdExpireAt(), ctx.orderId(), (int) (ctx.orderId() >>> 48), ctx.instrumentId());
        }
    }

    /// T-0230: whether the confirmation of a cancel for `orderId` is the confirmation of its
    /// expiry, so that the participant is told `Expired`, not `Cancelled`.
    ///
    /// @param orderId the order
    /// @return `true` if the monitor dispatched the cancel
    public boolean isExpiring(final long orderId) {
        return expiring.contains(orderId);
    }

    /// T-0230: the matching engine refused the expiry cancel of `orderId`. If the order is gone
    /// there is nothing to expire. Otherwise (an auction's cancel freeze, a halt) the order is
    /// still open past its expiry, and the cancel is tried again shortly.
    ///
    /// @param orderId the order
    /// @param stillOpen whether the refusal leaves the order open
    /// @param ctx the order's context, or `null`
    public void onRefusal(final long orderId, final boolean stillOpen, final @Nullable MutableOrderContext ctx) {
        if (!expiring.remove(orderId) || !stillOpen || ctx == null) {
            return;
        }
        register(clock.getAsLong() + RETRY_MILLIS, orderId, (int) (orderId >>> 48), ctx.instrumentId());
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
        Thread monitor = thread;
        if (monitor != null) {
            LockSupport.unpark(monitor);
        }
    }

    // --- private helpers ---

    private void dispatchExpiry(final GtdEntry entry) {
        try {
            MatchingCommand cancelCmd = cancelCommandFactory.buildCancel(
                    entry.sessionId(), entry.instrumentId(), entry.orderId());
            expiring.add(entry.orderId());
            if (!sessionDispatcher.dispatch(cancelCmd)) {
                expiring.remove(entry.orderId());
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
