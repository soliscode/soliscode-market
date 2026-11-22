/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.LeaseManager;

/// Polls the market-data lease on a background daemon thread and promotes
/// the standby to primary when the lease becomes acquirable.
///
/// Used exclusively in the `topology-b-marketdata-standby` profile (Feature 013,
/// Phase C). In the planned-handoff path, the operator calls
/// `LeaseManager.tryAcquire()` directly; this watcher handles unplanned
/// failover where the primary has crashed and the lease TTL has expired.
///
/// The poll interval is configurable. The recommended value is `min(ttlSeconds / 3, 3)`
/// seconds. When a very long poll interval is configured (e.g. in tests), the watcher
/// effectively does nothing automatically; lease acquisition is driven externally.
///
/// Thread safety: `running` is volatile; `leaseManager` is immutable after
/// construction; `onAcquired` is called at most once.
public class StandbyPromotionWatcher {

    private static final Logger LOG = LoggerFactory.getLogger(StandbyPromotionWatcher.class);

    private final LeaseManager leaseManager;
    private final MarketDataLeaseHolder leaseHolder;
    private final Runnable onAcquired;
    private final long pollIntervalMs;
    private volatile boolean running = false;
    private volatile boolean promoted = false;

    /// Creates a watcher with a polling interval derived from the TTL.
    ///
    /// The poll interval is `min(ttlSeconds / 3, 3)` seconds, but never less than 500ms.
    ///
    /// @param leaseManagerArg the underlying lease manager used to attempt acquisition
    /// @param leaseHolderArg the lease holder whose `isHeld()` state reflects acquisition
    /// @param onAcquiredArg callback invoked exactly once when the lease is acquired
    /// @param ttlSeconds the lease TTL in seconds; poll interval = min(ttl/3, 3) seconds
    public StandbyPromotionWatcher(
            final LeaseManager leaseManagerArg,
            final MarketDataLeaseHolder leaseHolderArg,
            final Runnable onAcquiredArg,
            final int ttlSeconds) {
        this(leaseManagerArg, leaseHolderArg, onAcquiredArg,
                Math.max(Math.min((long) ttlSeconds / 3, 3L) * 1000L, 500L));
    }

    /// Creates a watcher with an explicit poll interval in milliseconds.
    ///
    /// Use this constructor when the default TTL-derived interval is not appropriate,
    /// e.g. in tests where a very long interval is used to disable auto-promotion.
    ///
    /// @param leaseManagerArg the underlying lease manager used to attempt acquisition
    /// @param leaseHolderArg the lease holder whose `isHeld()` state reflects acquisition
    /// @param onAcquiredArg callback invoked exactly once when the lease is acquired
    /// @param pollIntervalMsArg the poll interval in milliseconds
    public StandbyPromotionWatcher(
            final LeaseManager leaseManagerArg,
            final MarketDataLeaseHolder leaseHolderArg,
            final Runnable onAcquiredArg,
            final long pollIntervalMsArg) {
        this.leaseManager = leaseManagerArg;
        this.leaseHolder = leaseHolderArg;
        this.onAcquired = onAcquiredArg;
        this.pollIntervalMs = pollIntervalMsArg;
    }

    /// Starts the background polling thread.
    public void start() {
        running = true;
        Thread t = new Thread(this::run, "md-standby-promotion-watcher");
        t.setDaemon(true);
        t.start();
        LOG.info("StandbyPromotionWatcher started (pollIntervalMs={})", pollIntervalMs);
    }

    /// Stops the polling thread. Called on context shutdown.
    public void stop() {
        running = false;
    }

    /// Fires the `onAcquired` callback. Called externally when the test (or the
    /// planned-handoff path) has acquired the lease and wants to notify the watcher.
    /// Idempotent: only fires once.
    public void notifyAcquired() {
        if (!promoted) {
            promoted = true;
            LOG.info("StandbyPromotionWatcher.notifyAcquired: firing onAcquired callback");
            onAcquired.run();
        }
    }

    private void run() {
        while (running && !promoted) {
            try {
                Thread.sleep(pollIntervalMs);
                if (!running || promoted) {
                    break;
                }
                if (!leaseHolder.isHeld()) {
                    long token = leaseManager.tryAcquire();
                    if (token >= 0 && leaseHolder.isHeld()) {
                        promoted = true;
                        LOG.info("StandbyPromotionWatcher: lease acquired (token={}), "
                                + "promoting standby", token);
                        onAcquired.run();
                    }
                } else {
                    // Already held (acquired externally)
                    promoted = true;
                    LOG.info("StandbyPromotionWatcher: lease already held, "
                            + "promotion complete");
                    onAcquired.run();
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (final Exception e) {
                LOG.warn("StandbyPromotionWatcher: error during promotion poll", e);
            }
        }
        LOG.info("StandbyPromotionWatcher stopped");
    }
}
