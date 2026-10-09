package com.soliscode.market.app.config;

import java.time.LocalDate;
import java.time.ZoneOffset;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.eod.ContinuousSettlementJob;
import com.soliscode.market.eod.EodController;

/// Enables Spring `@Scheduled` support and hosts cron-triggered jobs:
///
///
///   - Continuous settlement scan — runs every minute when EOD is configured.
///   - EOD admin-cut — runs at the configured cut time when EOD is configured.
///
///
/// All scheduled methods are no-ops when the relevant beans are absent (optional injection).
@Configuration
@Profile("session-active")
@EnableScheduling
public class SchedulingConfiguration {

    @Autowired(required = false)
    private ContinuousSettlementJob continuousSettlementJob;

    @Autowired(required = false)
    private EodController eodController;

    /// T-0218: the business date is the venue clock's date.
    @Autowired
    private VenueClock venueClock;

    /// Creates scheduling configuration.
    public SchedulingConfiguration() {}

    /// Continuous settlement scan — runs every 60 seconds.
    /// Processes fills whose settlement date has been reached.
    @Scheduled(fixedDelayString = "${market.eod.continuous-settlement-interval-ms:60000}")
    public void runContinuousSettlement() {
        if (continuousSettlementJob != null) {
            continuousSettlementJob.run(LocalDate.ofInstant(venueClock.instant(), ZoneOffset.UTC));
        }
    }

    /// EOD admin-cut check — runs every 60 seconds to detect whether the configured
    /// cut time has been reached for day-reset.
    @Scheduled(fixedDelayString = "${market.eod.admin-cut-check-interval-ms:60000}")
    public void checkEodAdminCut() {
        if (eodController != null) {
            eodController.recoverOnStartup();
        }
    }
}
