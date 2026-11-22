/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import com.soliscode.market.api.VenueClock;

/// Enables Spring `@Scheduled` support and hosts cron-triggered jobs:
///
///
///   - EOD admin-cut — runs at the configured cut time when EOD is configured.
///
///
/// All scheduled methods are no-ops when the relevant beans are absent (optional injection).
@Configuration
@Profile("session-active")
@EnableScheduling
public class SchedulingConfiguration {

    /// T-0248: the end-of-day run, whose administrative cut this poll checks, when there is one.
    private final ObjectProvider<EndOfDayRun> endOfDayRun;

    /// T-0218: the business date is the venue clock's date.
    private final VenueClock venueClock;

    private volatile @Nullable LastRun eodCheck;

    /// Creates scheduling configuration.
    ///
    /// @param endOfDayRunArg the end-of-day run, absent when this process runs none
    /// @param venueClockArg the venue clock
    public SchedulingConfiguration(final ObjectProvider<EndOfDayRun> endOfDayRunArg,
                                   final VenueClock venueClockArg) {
        this.endOfDayRun = endOfDayRunArg;
        this.venueClock = venueClockArg;
    }

    /// The administrative cut (T-0248, Feature 029 Rule EOD-1): every
    /// `market.eod.admin-cut-check-interval-ms` (default 60 s) the end-of-day run is asked whether a
    /// cut has passed with no end of day yet ([EndOfDayRun#onAdminCutCheck]); with another trigger
    /// it does nothing.
    @Scheduled(fixedDelayString = "${market.eod.admin-cut-check-interval-ms:60000}")
    public void checkEodAdminCut() {
        String outcome = "no end-of-day run in this process";
        try {
            EndOfDayRun run = endOfDayRun.getIfAvailable();
            if (run != null && run.trigger() != EndOfDayRun.Trigger.ADMIN_CUT) {
                outcome = "the end-of-day trigger is " + run.trigger() + ", not ADMIN_CUT";
            } else if (run != null) {
                EndOfDayRun.Result result = run.onAdminCutCheck();
                outcome = result == null ? "no administrative cut due"
                        : result.outcome() + " for " + result.businessDate() + ": " + result.detail();
            }
        } catch (final RuntimeException e) {
            outcome = "failed: " + e;
            throw e;
        } finally {
            eodCheck = new LastRun(venueClock.instant(), outcome);
        }
    }

    /// T-0242 (ADR-040 rule 2.7) — the poll as a timed task. A poll has no next firing in venue
    /// time: it wakes on a real-time interval. (The continuous settlement scan was retired by
    /// T-0253.)
    ///
    /// @return the end-of-day check
    public List<TimedTaskStatus> timedTasks() {
        return List.of(status("poll/end-of-day/admin-cut-check", eodCheck));
    }

    private static TimedTaskStatus status(final String name, final @Nullable LastRun last) {
        return new TimedTaskStatus(name, null, last == null ? null : last.at(),
                last == null ? TimedTaskStatus.NOT_YET : last.outcome());
    }

    /// When a poll last ran and what it did.
    private record LastRun(Instant at, String outcome) {
    }
}
