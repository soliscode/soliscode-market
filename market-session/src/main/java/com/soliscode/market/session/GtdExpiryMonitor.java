/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.Transport;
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

    private static final Logger LOG = LoggerFactory.getLogger(GtdExpiryMonitor.class);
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
    /// T-0513: counts [#forget]; guarded by `lock`.
    private long generation;

    /// T-0230: orders whose expiry cancel has been dispatched and not yet answered. The cancel's
    /// confirmation is reported to the participant as an expiry, not a cancellation.
    private final Set<Long> expiring = ConcurrentHashMap.newKeySet();
    /// T-0236: orders already past their expiry when the session layer recovered, whose expiry
    /// cancel has not been answered yet. Logons are held while there are any (F-009 Rule P-20).
    private final Set<Long> overdueAtRecovery = ConcurrentHashMap.newKeySet();
    private final AtomicInteger expiredAtRecovery = new AtomicInteger();
    /// T-0242: by instrument id, the instrument's next open; see [#setNextOpen].
    private volatile @Nullable IntToLongFunction nextOpen;
    private volatile long lastDispatchMillis = -1L;
    private volatile String lastDispatchOutcome = "";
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
        LOG.info("GTD expiry monitor started: {} order(s) registered", pendingCount());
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
            overdueAtRecovery.remove(orderId);
        }
    }

    /// T-0236 (F-009 Rule P-20): expires, on the caller's thread, every registered order whose
    /// expiry has already passed. Called once after the session layer has recovered its orders
    /// and before it takes logons: until each of these cancels is answered,
    /// [#overdueExpiryPending] holds, and the acceptor refuses logons.
    ///
    /// @return how many orders were overdue
    public int expireOverdue() {
        return expireAtRecovery(instrumentId -> false);
    }

    /// T-0242 (ADR-040, misfire policy "Catch up"): as [#expireOverdue], and also expires each
    /// order of an instrument that is closed now whose expiry falls before the instrument's
    /// next open: the close that would have expired it happened while the venue was down.
    ///
    /// @param closedNow whether an instrument, by id, is outside its trading hours now
    /// @return how many orders were expired
    public int expireAtRecovery(final IntPredicate closedNow) {
        return recover(List.of(), closedNow);
    }

    /// T-0251 (F-009 Rule P-20): registers the orders the session layer recovered and expires,
    /// on the caller's thread, those already due (as [#expireAtRecovery]), as one step.
    ///
    /// The monitor's own thread is running by now. Registering the orders first and looking for
    /// the overdue ones afterwards let that thread take an overdue order in between: it sent
    /// the expiry, but the order was never marked as one logons wait for, and the gate opened
    /// without its confirmation. Here the orders are registered, the due ones taken out and
    /// marked while the queue is locked, so the monitor's thread never sees them.
    ///
    /// @param recovered the contexts of the orders still open after recovery
    /// @param closedNow whether an instrument, by id, is outside its trading hours now
    /// @return how many orders were expired
    public int recover(final Iterable<MutableOrderContext> recovered, final IntPredicate closedNow) {
        long now = clock.getAsLong();
        IntToLongFunction opens = nextOpen;
        List<GtdEntry> due;
        synchronized (lock) {
            for (final MutableOrderContext ctx : recovered) {
                track(ctx);
            }
            due = take(e -> e.expireAt() <= now || (opens != null
                    && closedNow.test(e.instrumentId()) && e.expireAt() < opens.applyAsLong(e.instrumentId())));
            for (final GtdEntry entry : due) {
                if (!entry.suspended()) { // no confirmation comes for a suspended order's end
                    overdueAtRecovery.add(entry.orderId());
                }
            }
        }
        for (final GtdEntry entry : due) {
            dispatchExpiry(entry);
        }
        expiredAtRecovery.addAndGet(due.size());
        if (!due.isEmpty()) {
            LOG.info("GTD recovery: {} order(s) past their expiry or their last close, expiring before logons",
                    due.size());
        }
        return due.size();
    }

    /// T-0513: forgets every registered order, and those whose expiry is on its way: a gateway
    /// that reads its state back again registers the orders of the new state ([#recover]).
    public void forget() {
        synchronized (lock) {
            expiryQueue.clear();
            generation++; // what the monitor's thread has taken already is not sent, and not queued again
        }
        expiring.clear();
        overdueAtRecovery.clear();
    }

    /// T-0242: sets how the monitor learns when an instrument next opens (the instruments'
    /// schedules and the trading calendar, on the venue clock). Without it a close expires
    /// nothing.
    ///
    /// @param nextOpenArg by instrument id, the next open in epoch milliseconds
    public void setNextOpen(final @Nullable IntToLongFunction nextOpenArg) {
        this.nextOpen = nextOpenArg;
    }

    /// T-0242 (F-004 Rule TIF-2, ADR-040 rule 2.3): the instrument has become `CLOSED`. Expires
    /// each of its orders due before its next open. Called in the session layer, on the thread
    /// that delivers the instrument's `PHASE_CHANGE`, in whichever process the scheduler runs.
    ///
    /// @param instrumentId the instrument that closed
    /// @return how many orders were expired
    public int onInstrumentClosed(final int instrumentId) {
        IntToLongFunction opens = nextOpen;
        return opens == null ? 0 : expireDueBefore(instrumentId, opens.applyAsLong(instrumentId));
    }

    /// T-0242 (ADR-040 rule 2.7): when the next registered order expires.
    ///
    /// @return the expiry in epoch milliseconds, or `-1` if no order is registered
    public long nextExpiryMillis() {
        synchronized (lock) {
            GtdEntry next = expiryQueue.peek();
            return next == null ? -1L : next.expireAt();
        }
    }

    /// T-0242 (ADR-040 rule 2.7): when the monitor last sent an expiry.
    ///
    /// @return the venue time in epoch milliseconds, or `-1` if it has sent none
    public long lastDispatchMillis() {
        return lastDispatchMillis;
    }

    /// T-0242 (ADR-040 rule 2.7): what the last expiry the monitor sent did.
    ///
    /// @return the outcome, or an empty string if it has sent none
    public String lastDispatchOutcome() {
        return lastDispatchOutcome;
    }

    /// T-0236: how many orders were found past their expiry at recovery.
    ///
    /// @return the count
    public int expiredAtRecovery() {
        return expiredAtRecovery.get();
    }

    /// T-0236: whether an order that was overdue at recovery is still waiting for its expiry to
    /// be confirmed.
    ///
    /// @return `true` while logons must be held
    public boolean overdueExpiryPending() {
        return !overdueAtRecovery.isEmpty();
    }

    /// T-0236 (F-004 Rule TIF-2): the market has closed. Expires every registered order of the
    /// instrument whose expiry falls before `nextOpenMillis`, the next time the instrument
    /// trades: such an order could never trade again, so it ends with the trading day, not at
    /// its own later expiry time. Orders due at or after the next open stay.
    ///
    /// @param instrumentId the instrument that closed, or `-1` for every instrument
    /// @param nextOpenMillis the instrument's next open, in epoch milliseconds
    /// @return how many orders were expired
    public int expireDueBefore(final int instrumentId, final long nextOpenMillis) {
        List<GtdEntry> due = take(e -> e.expireAt() < nextOpenMillis
                && (instrumentId < 0 || e.instrumentId() == instrumentId));
        for (final GtdEntry entry : due) {
            dispatchExpiry(entry);
        }
        if (!due.isEmpty()) {
            LOG.info("GTD close: {} order(s) of instrument {} due before the next open, expired",
                    due.size(), instrumentId);
        }
        return due.size();
    }

    private List<GtdEntry> take(final Predicate<GtdEntry> which) {
        List<GtdEntry> taken = new ArrayList<>();
        synchronized (lock) {
            for (Iterator<GtdEntry> it = expiryQueue.iterator(); it.hasNext();) {
                GtdEntry entry = it.next();
                if (which.test(entry)) {
                    it.remove();
                    taken.add(entry);
                }
            }
        }
        taken.sort(null);
        return taken;
    }

    /// T-0230: registers an order for expiry if it is good-till-date with an expiry time. Used
    /// for an accepted order and, after a session-layer restart, for each order still open.
    ///
    /// @param ctx the order's context
    public void track(final MutableOrderContext ctx) {
        if (ctx.timeInForce() == TimeInForce.GTD.wireValue() && ctx.gtdExpireAt() > 0) {
            unregister(ctx.orderId());
            // T-0543 (ADR 056, section 2): the engine never had a suspended order, so its expiry is
            // an entry of its own, not a cancel (T-0516's fault). The queued expiry itself says so:
            // an expiry that this monitor's thread has already taken stays a suspended order's,
            // whatever happens to the order meanwhile.
            synchronized (lock) {
                expiryQueue.add(new GtdEntry(ctx.gtdExpireAt(), ctx.orderId(), (int) (ctx.orderId() >>> 48),
                        ctx.instrumentId(), ctx.isSuspended()));
                lock.notifyAll();
            }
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
        // T-0236: a refused expiry no longer holds logons. If the order is gone there is nothing
        // to wait for; if cancels are frozen it expires when they thaw, as for a running venue.
        overdueAtRecovery.remove(orderId);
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
            expiryQueue.add(new GtdEntry(expireAt, orderId, sessionId, instrumentId, false));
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
                    } catch (final InterruptedException e) {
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
            final List<GtdEntry> due;
            final long taken;
            synchronized (lock) {
                due = take(e -> e.expireAt() <= now);
                taken = generation;
            }
            for (final GtdEntry expired : due) {
                dispatchExpiry(expired, taken);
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
        final long now;
        synchronized (lock) {
            now = generation;
        }
        dispatchExpiry(entry, now);
    }

    /// Sends an order's expiry, unless the orders were forgotten ([#forget]) since the entry was
    /// taken (`taken` is the generation then): an entry of a state that was dropped is not sent,
    /// and is not queued again.
    private void dispatchExpiry(final GtdEntry entry, final long taken) {
        try {
            synchronized (lock) {
                if (taken != generation) {
                    return;
                }
            }
            lastDispatchMillis = clock.getAsLong();
            if (entry.suspended()) {
                endSuspended(entry, taken);
                return;
            }
            MatchingCommand cancelCmd = cancelCommandFactory.buildCancel(
                    entry.sessionId(), entry.instrumentId(), entry.orderId());
            expiring.add(entry.orderId());
            if (!sessionDispatcher.dispatch(cancelCmd)) {
                expiring.remove(entry.orderId());
                // T-0150: re-queue so the next sweep retries instead of the
                // order silently never expiring.
                lastDispatchOutcome = "failed: queue full, order " + entry.orderId() + " requeued";
                LOG.error("GTD expiry dispatch FAILED (queue full): orderId={} — requeued",
                        entry.orderId());
                synchronized (lock) {
                    if (taken == generation) {
                        expiryQueue.add(entry);
                    }
                }
                return;
            }
            lastDispatchOutcome = "expiry of order " + entry.orderId() + " sent";
            LOG.info("GTD expiry dispatched: orderId={} sessionId={}",
                    entry.orderId(), entry.sessionId());
        } catch (final Exception e) {
            lastDispatchOutcome = "failed: " + e;
            LOG.error("Failed to dispatch GTD expiry for orderId={}", entry.orderId(), e);
        }
    }

    /// T-0543: a suspended order's expiry is the end entry of its record in the shard's log. The
    /// replies to its client, and the order's context, are T-0496's.
    private void endSuspended(final GtdEntry entry, final long taken) {
        if (!sessionDispatcher.dispatchSuspendedEnd(entry.instrumentId(), entry.orderId(), Transport.END_EXPIRED,
                "", 0L)) {
            lastDispatchOutcome = "failed: suspended order " + entry.orderId() + " requeued";
            LOG.error("The end of suspended order {} at its expiry was not sent; requeued", entry.orderId());
            synchronized (lock) {
                if (taken == generation) {
                    expiryQueue.add(entry);
                }
            }
            return;
        }
        lastDispatchOutcome = "end of suspended order " + entry.orderId() + " sent";
        LOG.info("Suspended order {} of session {} ended at its expiry", entry.orderId(), entry.sessionId());
    }

    /// T-0543: a suspended order was ended by its client's cancel: its expiry, if it is still
    /// queued, sends nothing. One that this monitor's thread has already taken is sent as the
    /// suspended order's end that it is (a second end, which names no record), never as a cancel.
    ///
    /// @param orderId the order
    public void suspendedEnded(final long orderId) {
        synchronized (lock) {
            expiryQueue.removeIf(entry -> entry.orderId() == orderId && entry.suspended());
        }
    }

    /// GTD expiry entry sorted by expireAt time (ascending).
    private record GtdEntry(long expireAt, long orderId, int sessionId, int instrumentId, boolean suspended)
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
