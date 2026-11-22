/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Monitors standby lag between the BookChanged stream tail and the last-applied position.
///
/// Runs within the MD-side event loop (called at ~1-second intervals via
/// checkLag()). Computes the lag between the stream tail and the standby's last-applied
/// event position. Emits a WARN log when lag exceeds the configured threshold.
///
/// Active in both primary and standby roles.
public class MarketDataStandbyLagMonitor {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataStandbyLagMonitor.class);

    private final BookChangedStreamPositionProvider positionProvider;
    private final long lagAlertThreshold;

    private volatile long currentLag = 0L;

    /// Creates a lag monitor with the given position provider and threshold.
    ///
    /// @param positionProviderArg provides the stream tail position
    /// @param lagAlertThresholdArg lag threshold triggering a warning
    public MarketDataStandbyLagMonitor(
            final BookChangedStreamPositionProvider positionProviderArg,
            final long lagAlertThresholdArg) {
        this.positionProvider = positionProviderArg;
        this.lagAlertThreshold = lagAlertThresholdArg;
    }

    /// Checks and updates current lag. Called periodically from the MD event loop.
    ///
    /// @param lastAppliedPosition the last event position applied by the MD event loop
    public void checkLag(final long lastAppliedPosition) {
        long tail = positionProvider.tailPosition();
        long lag = tail - lastAppliedPosition;
        currentLag = lag;
        if (lag > lagAlertThreshold) {
            LOG.warn("MarketData standby lag too high: lag={} threshold={}", lag, lagAlertThreshold);
            // In a complete implementation, increment the marketdata.ha.standby.lag.events counter
        }
    }

    /// Returns the most recently computed lag value.
    /// Volatile read -- no side effects.
    ///
    /// @return the current lag in events
    public long currentLag() {
        return currentLag;
    }
}
