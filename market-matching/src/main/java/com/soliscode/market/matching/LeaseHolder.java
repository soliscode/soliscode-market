/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.LeaseManager;

/// Background heartbeat thread that maintains an active lease.
///
/// Exposes `.isHeld()` and `.currentFencingToken()` for the hot path
/// without any synchronization cost.
///
/// Thread safety: `.isHeld()` and `.currentFencingToken()` are safe to
/// call from any thread. Start/stop are not thread-safe.
public final class LeaseHolder implements Runnable, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(LeaseHolder.class);

    private final LeaseManager leaseManager;
    private final long heartbeatIntervalMs;
    private volatile boolean held;
    private volatile long fencingToken;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Runnable onAcquired;
    private @Nullable Thread thread;

    /// Creates a lease holder with the given manager and heartbeat interval.
    ///
    /// @param leaseManagerArg the underlying lease manager
    /// @param heartbeatIntervalMsArg interval between heartbeats in ms
    public LeaseHolder(final LeaseManager leaseManagerArg, final long heartbeatIntervalMsArg) {
        this(leaseManagerArg, heartbeatIntervalMsArg, () -> { });
    }

    /// T-0092 — as above, told each time the lease is acquired (a standby matching process
    /// promotes its instruments then).
    ///
    /// @param leaseManagerArg the underlying lease manager
    /// @param heartbeatIntervalMsArg interval between heartbeats in ms
    /// @param onAcquiredArg called on the heartbeat thread when the lease is acquired
    public LeaseHolder(final LeaseManager leaseManagerArg, final long heartbeatIntervalMsArg,
            final Runnable onAcquiredArg) {
        this.leaseManager = leaseManagerArg;
        this.heartbeatIntervalMs = heartbeatIntervalMsArg;
        this.onAcquired = onAcquiredArg;
        this.held = false;
        this.fencingToken = -1L;
    }

    /// Starts the heartbeat thread and attempts to acquire the lease.
    public void start() {
        running.set(true);
        thread = new Thread(this, "lease-heartbeat");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void run() {
        while (running.get()) {
            if (!held) {
                long token = leaseManager.tryAcquire();
                if (token >= 0) {
                    fencingToken = token;
                    held = true;
                    LOG.info("Lease acquired, fencingToken={}", token);
                    onAcquired.run();
                }
            } else {
                leaseManager.heartbeat(fencingToken);
                if (!leaseManager.isHeld()) {
                    // T-0092: the lease was lost (it expired, or was taken over): try again.
                    held = false;
                    LOG.warn("Lease lost, fencingToken={}", fencingToken);
                }
            }
            try {
                Thread.sleep(heartbeatIntervalMs);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /// Returns `true` if this process currently holds the lease.
    ///
    /// @return `true` if the lease is held
    public boolean isHeld() { return held; }

    /// Returns the current fencing token (valid only when held).
    ///
    /// @return the fencing token
    public long currentFencingToken() { return fencingToken; }

    /// Voluntarily releases the lease and stops the heartbeat thread.
    @Override
    public void close() {
        running.set(false);
        if (held) {
            leaseManager.release(fencingToken);
            held = false;
        }
        if (thread != null) {
            thread.interrupt();
        }
    }
}
