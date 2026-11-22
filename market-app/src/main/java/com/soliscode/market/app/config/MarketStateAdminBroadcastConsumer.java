/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

/// Session-side daemon-thread consumer that polls the
/// `AdminBroadcastChannel` and applies `MARKET_STATE_OPEN` /
/// `MARKET_STATE_CLOSE` admin commands to `MarketStateManager`.
///
/// T-0091 Phase C-5. This is the receiving counterpart of the publish path
/// `TradingScheduler` calls from `admin-active` (Phase C-3). The full chain
/// under ROLE_DRIVEN Topology B:
///
/// ```
///   admin-active  TradingScheduler.publishMarketStateOpen(...)
///         │
///         ▼
///   AdminBroadcastChannel (PRIMARY) → Chronicle Queue file
///                                                  │
///                                                  ▼
///   session-active  AdminBroadcastChannel (TAILER) → poll()
///                                                  │
///                                                  ▼
///                  MarketStateAdminBroadcastConsumer.dispatch(record)
///                                                  │
///                                                  ▼
///                  MarketStateManager.open() — FIX logons now accepted
/// ```
///
/// Records carrying other admin command types are logged at DEBUG and
/// ignored. Future C-X work can hook additional dispatchers (e.g.
/// `SUSPEND_PARTICIPANT`, `BLOCK_TARGET`) into this consumer or factor a
/// shared dispatcher out of `ConfigBroadcastTailer` and reuse here.
///
/// **Threading**: one daemon thread polls in a tight loop with
/// `LockSupport.parkNanos` between empty polls. `start()` / `stop()` are
/// idempotent.
public final class MarketStateAdminBroadcastConsumer {

    private static final Logger LOG =
            LoggerFactory.getLogger(MarketStateAdminBroadcastConsumer.class);

    /// Minimum park duration — floor on `parkNanosOnIdle` to avoid pegging
    /// a CPU when the channel is empty.
    private static final long MIN_PARK_NANOS = 1_000L;

    private final AdminBroadcastChannel channel;
    private final MarketStateManager marketStateManager;
    private final long parkNanosOnIdle;
    private final String threadName;

    private final AtomicBoolean running = new AtomicBoolean();
    private volatile @Nullable Thread thread;

    /// Creates a consumer over the given channel + state manager.
    ///
    /// @param channelArg inbound admin broadcast channel (TAILER mode)
    /// @param marketStateManagerArg the session-layer market gate
    /// @param parkNanosOnIdleArg park-between-polls duration (floor 1µs)
    /// @param threadNameArg name for the daemon thread
    public MarketStateAdminBroadcastConsumer(
            final AdminBroadcastChannel channelArg,
            final MarketStateManager marketStateManagerArg,
            final long parkNanosOnIdleArg,
            final String threadNameArg) {
        this.channel = channelArg;
        this.marketStateManager = marketStateManagerArg;
        this.parkNanosOnIdle = Math.max(parkNanosOnIdleArg, MIN_PARK_NANOS);
        this.threadName = threadNameArg != null ? threadNameArg : "market-state-admin-broadcast";
    }

    /// Convenience constructor with default 100µs park + standard thread name.
    ///
    /// @param channelArg            the admin broadcast channel to poll
    /// @param marketStateManagerArg the manager to dispatch market-state changes to
    public MarketStateAdminBroadcastConsumer(
            final AdminBroadcastChannel channelArg,
            final MarketStateManager marketStateManagerArg) {
        this(channelArg, marketStateManagerArg, 100_000L, "market-state-admin-broadcast");
    }

    /// Starts the daemon thread. Idempotent.
    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        thread = new Thread(this::loop, threadName);
        thread.setDaemon(true);
        thread.start();
        LOG.info("market-state.admin-broadcast.consumer.start thread={}", threadName);
    }

    /// Stops the daemon thread and waits up to 2 seconds for graceful
    /// termination. Idempotent.
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(2_000);
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        LOG.info("market-state.admin-broadcast.consumer.stop thread={}", threadName);
    }

    /// Drains any records currently on the channel synchronously, applying
    /// each. Intended for tests that want deterministic propagation
    /// without a running daemon thread.
    ///
    /// @return number of records drained
    public int drainNow() {
        int drained = 0;
        while (channel.poll(this::dispatch)) {
            drained++;
        }
        return drained;
    }

    private void loop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            boolean advanced = false;
            try {
                advanced = channel.poll(this::dispatch);
            } catch (final Throwable t) {
                LOG.error("market-state.admin-broadcast.consumer.error thread={}",
                        threadName, t);
            }
            if (!advanced) {
                LockSupport.parkNanos(parkNanosOnIdle);
            }
        }
    }

    private void dispatch(final AdminBroadcastFrame.Decoded record) {
        byte commandType = record.commandType();
        if (commandType == (byte) AdminCommandType.MARKET_STATE_OPEN.wireValue()) {
            marketStateManager.open();
            LOG.info("Applied MARKET_STATE_OPEN (correlationId={}, principal={}, reason='{}')",
                    record.correlationId(), record.principalName(), record.reason());
        } else if (commandType == (byte) AdminCommandType.MARKET_STATE_CLOSE.wireValue()) {
            marketStateManager.close();
            LOG.info("Applied MARKET_STATE_CLOSE (correlationId={}, principal={}, reason='{}')",
                    record.correlationId(), record.principalName(), record.reason());
        } else {
            // Other admin command types flow through the same channel for
            // other consumers (e.g. config tailer, future membership/instrument
            // tailers). Ignore here; logging at DEBUG to keep the steady-state
            // log volume low.
            if (LOG.isDebugEnabled()) {
                LOG.debug("Ignoring admin broadcast record with commandType={}", commandType);
            }
        }
    }
}
