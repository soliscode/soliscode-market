/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.etcd.EtcdCoordinatorLease;

/// Lifecycle wrapper around [EtcdCoordinatorLease].
///
/// On [#start()], runs an acquire-loop on a background thread: if the
/// lease is unclaimed, tries to acquire; on success, starts a renew-loop
/// that calls `keepAliveOnce` every `ttlSeconds / 3`. The wrapper exposes
/// [#isActive()] for the rest of the coordinator's code to check whether
/// it is the authoritative coordinator.
///
/// On lease loss (renew fails — partition, GC pause, etcd outage) the
/// wrapper marks itself inactive, calls the optional [#onLost] callback,
/// and re-enters the acquire-loop.
///
/// **State machine** (also per design.md §3.1):
///
/// ```
///     STANDBY  ── tryAcquire succeeds ──▶  ACTIVE
///     STANDBY  ◀── tryAcquire fails  ──────────── (keep polling)
///     ACTIVE   ── keepAlive fails ──▶ STANDBY    (acquire-loop resumes)
/// ```
///
/// Thread safety: [#isActive()] and [#currentHolder()] are safe to call
/// from any thread; internal state is guarded by atomic / volatile.
public final class CoordinatorLeaseManager implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CoordinatorLeaseManager.class);

    private final EtcdCoordinatorLease lease;
    private final String coordinatorId;
    private final long renewIntervalSeconds;
    private final long acquirePollIntervalMillis;
    private final Runnable onAcquired;
    private final Runnable onLost;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean active = false;
    private volatile long currentLeaseId = -1L;

    private @Nullable ScheduledExecutorService scheduler;
    private @Nullable ScheduledFuture<?> renewFuture;
    private @Nullable Thread acquireThread;

    /// Creates a lease manager that contends for and renews the coordinator lease.
    ///
    /// @param leaseArg the etcd-backed lease primitive
    /// @param coordinatorIdArg this coordinator's identity
    /// @param ttlSecondsArg the lease TTL in seconds
    /// @param onAcquiredArg callback invoked when leadership is acquired
    /// @param onLostArg callback invoked when leadership is lost
    public CoordinatorLeaseManager(final EtcdCoordinatorLease leaseArg,
                                     final String coordinatorIdArg,
                                     final long ttlSecondsArg,
                                     final Runnable onAcquiredArg,
                                     final Runnable onLostArg) {
        this.lease = leaseArg;
        this.coordinatorId = coordinatorIdArg;
        this.renewIntervalSeconds = Math.max(1, ttlSecondsArg / 3);
        this.acquirePollIntervalMillis = Math.max(100, ttlSecondsArg * 100L);
        this.onAcquired = onAcquiredArg;
        this.onLost = onLostArg;
    }

    /// Starts the acquire-loop. Returns immediately; readiness is signaled
    /// via [#isActive()] (poll) or the `onAcquired` callback.
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "coordinator-lease-renew-" + coordinatorId);
            t.setDaemon(true);
            return t;
        });
        acquireThread = new Thread(this::acquireLoop, "coordinator-lease-acquire-" + coordinatorId);
        acquireThread.setDaemon(true);
        acquireThread.start();
    }

    /// Returns whether this manager currently holds the coordinator lease.
    ///
    /// @return `true` if this coordinator currently holds the lease
    public boolean isActive() {
        return active;
    }

    /// T-0266: whether this coordinator contends for the lease ([#start] was called). One that does
    /// not (the coordinators the orchestrator runs today: nothing starts their lease) acts as the
    /// only one.
    ///
    /// @return whether it contends
    public boolean isContending() {
        return running.get();
    }

    /// Returns the current lease holder's coordinator id, if any.
    ///
    /// @return the current lease holder's id, or empty if the lease is unheld
    public Optional<String> currentHolder() {
        return lease.currentHolder();
    }

    /// Returns this coordinator's identity.
    ///
    /// @return this coordinator's id
    public String coordinatorId() {
        return coordinatorId;
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ScheduledFuture<?> f = renewFuture;
        if (f != null) {
            f.cancel(true);
        }
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
        }
        Thread t = acquireThread;
        if (t != null) {
            t.interrupt();
        }
        if (active && currentLeaseId >= 0) {
            lease.revoke(currentLeaseId);
        }
        active = false;
        currentLeaseId = -1L;
    }

    private void acquireLoop() {
        while (running.get()) {
            if (active) {
                // Already active — renew-loop handles transitions out of
                // ACTIVE; just sleep until something changes.
                LockSupport.parkNanos(Duration.ofMillis(acquirePollIntervalMillis).toNanos());
                continue;
            }
            try {
                Optional<Long> acquired = lease.tryAcquire(coordinatorId);
                if (acquired.isPresent()) {
                    currentLeaseId = acquired.get();
                    active = true;
                    scheduleRenew();
                    try {
                        onAcquired.run();
                    } catch (final RuntimeException e) {
                        LOG.warn("onAcquired callback threw: {}", e.getMessage(), e);
                    }
                } else {
                    LockSupport.parkNanos(
                        Duration.ofMillis(acquirePollIntervalMillis).toNanos());
                }
            } catch (final RuntimeException e) {
                LOG.warn("acquire attempt failed: {}", e.getMessage());
                LockSupport.parkNanos(
                    Duration.ofMillis(acquirePollIntervalMillis).toNanos());
            }
        }
    }

    private void scheduleRenew() {
        ScheduledExecutorService s = scheduler;
        if (s == null) {
            return;
        }
        renewFuture = s.scheduleAtFixedRate(
            this::tickRenew, renewIntervalSeconds, renewIntervalSeconds, TimeUnit.SECONDS);
    }

    private void tickRenew() {
        long leaseId = currentLeaseId;
        if (leaseId < 0) {
            return;
        }
        boolean ok;
        try {
            ok = lease.keepAliveOnce(leaseId);
        } catch (final RuntimeException e) {
            LOG.warn("keepAlive threw: {}", e.getMessage());
            ok = false;
        }
        if (!ok) {
            LOG.warn("Coordinator lease lost (leaseId={}); transitioning to STANDBY", leaseId);
            active = false;
            currentLeaseId = -1L;
            ScheduledFuture<?> f = renewFuture;
            if (f != null) {
                f.cancel(false);
            }
            try {
                onLost.run();
            } catch (final RuntimeException e) {
                LOG.warn("onLost callback threw: {}", e.getMessage(), e);
            }
            // Acquire-loop notices active=false on its next iteration and
            // resumes polling.
        }
    }
}
