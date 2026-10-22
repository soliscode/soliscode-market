package com.soliscode.market.app.config;

import java.time.Instant;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.eod.EodController;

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

    @Autowired(required = false)
    private EodController eodController;

    /// T-0218: the business date is the venue clock's date.
    @Autowired
    private VenueClock venueClock;

    private volatile @Nullable LastRun eodCheck;

    /// Creates scheduling configuration.
    public SchedulingConfiguration() {}

    /// EOD admin-cut check — runs every 60 seconds to detect whether the configured
    /// cut time has been reached for day-reset.
    @Scheduled(fixedDelayString = "${market.eod.admin-cut-check-interval-ms:60000}")
    public void checkEodAdminCut() {
        String outcome = "no end-of-day controller in this process";
        try {
            if (eodController != null) {
                // The end-of-day run has its own triggers (EndOfDayRun, T-0238); this poll starts none.
                // T-0247: nothing to recover here: the run finds its EOD_CUT marker itself.
                outcome = "checked; the end-of-day run is triggered elsewhere (end-of-day/run)";
            }
        } catch (RuntimeException e) {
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
