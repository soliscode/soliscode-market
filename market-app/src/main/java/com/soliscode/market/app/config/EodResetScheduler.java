/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/// Coordinates the end-of-day reset sequence: sends CANCEL_ALL_DAY to the
/// matching engine, then delegates to `TradingScheduler` for volume reset
/// and PRE_OPEN transition.
///
/// Can be invoked programmatically from `EodController` (via the
/// `nextDayInitCallback` Runnable) or from a scheduled trigger in
/// `market-app`.
///
/// Thread safety: intended for single-threaded invocation from the EOD
/// controller thread or a scheduled executor.
@Component
@Profile("admin-active")
@ConditionalOnProperty(name = "market.eod.enabled", havingValue = "true",
        matchIfMissing = true)
public class EodResetScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(EodResetScheduler.class);

    private final TradingScheduler tradingScheduler;

    /// Creates an EOD reset scheduler.
    ///
    /// @param tradingSchedulerArg the trading scheduler that owns transport and
    ///     state-transition logic
    public EodResetScheduler(final TradingScheduler tradingSchedulerArg) {
        this.tradingScheduler = tradingSchedulerArg;
    }

    /// Runs the full end-of-day reset sequence:
    ///
    ///   1. CANCEL_ALL_DAY via matching transport (inside TradingScheduler)
    ///   2. DailyVolumeStore reset
    ///   3. All instruments to PRE_OPEN
    ///
    public void runEndOfDayReset() {
        LOG.info("EodResetScheduler: initiating end-of-day reset");
        tradingScheduler.runEndOfDayReset();
        LOG.info("EodResetScheduler: end-of-day reset complete");
    }
}
