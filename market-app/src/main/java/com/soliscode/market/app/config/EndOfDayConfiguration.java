package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.DailyVolumeStore;

/// Wires the venue's end of day (T-0238, ADR-040 decision 5) in the session layer's process:
/// the run, the record of the last completed business date, and its three triggers.
///
/// The run does not depend on settlement being configured (`market.eod.output-dir`): Day
/// orders are cancelled and the daily counters reset either way.
@Configuration
@Profile("session-active")
public class EndOfDayConfiguration {

    private static final Logger log = LoggerFactory.getLogger(EndOfDayConfiguration.class);

    /// Creates the end-of-day configuration.
    public EndOfDayConfiguration() {}

    /// The record of the last business date for which end of day was completed.
    ///
    /// Kept in `market.eod.state-dir` if that is set; otherwise, with persistence enabled, in a
    /// directory `end-of-day` beside the snapshot directory; otherwise in memory, where a
    /// restart starts afresh.
    ///
    /// @param eod end-of-day properties
    /// @param persistence persistence properties
    /// @return the ledger
    @Bean
    public EndOfDayLedger endOfDayLedger(final ObjectProvider<EodProperties> eod,
            final ObjectProvider<PersistenceProperties> persistence) {
        Path directory = stateDirectory(eod.getIfAvailable(), persistence.getIfAvailable());
        if (directory == null) {
            log.info("End of day: no state directory; the last completed business date is kept in memory");
        } else {
            log.info("End of day: the last completed business date is kept in {}", directory);
        }
        return new EndOfDayLedger(directory);
    }

    /// The end-of-day run, told of each instrument's close by the outbound-event poller.
    ///
    /// @param matchingTransport the session-side matching transport
    /// @param dailyVolumeStore the daily volume counters
    /// @param instrumentsProps the venue's instruments
    /// @param tradingSessions the schedules and the trading calendar
    /// @param venueClock the venue clock
    /// @param endOfDayLedger the record of the last completed business date
    /// @param eodController the settlement cut, where settlement is configured
    /// @param eod end-of-day properties (`market.eod.trigger`)
    /// @param poller the outbound-event poller, which reports each instrument's close
    /// @param testReset the test reset, where it is enabled: it starts end of day afresh
    /// @return the end-of-day run
    @Bean(destroyMethod = "stop")
    public EndOfDayRun endOfDayRun(
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final DailyVolumeStore dailyVolumeStore,
            final InstrumentsProperties instrumentsProps,
            final TradingSessions tradingSessions,
            final VenueClock venueClock,
            final EndOfDayLedger endOfDayLedger,
            final ObjectProvider<EodController> eodController,
            final ObjectProvider<EodProperties> eod,
            final ObjectProvider<ArtioOutboundEventPoller> poller,
            final ObjectProvider<TestResetService> testReset) {
        List<Integer> instrumentIds = instrumentsProps.instruments() == null ? List.of()
                : instrumentsProps.instruments().stream().map(InstrumentsProperties.InstrumentConfig::id).toList();
        EodController controller = eodController.getIfAvailable();
        Consumer<LocalDate> settlement = controller == null ? null : controller::runAdminCut;
        EndOfDayRun run = new EndOfDayRun(matchingTransport, dailyVolumeStore, instrumentIds, tradingSessions,
                venueClock, endOfDayLedger, settlement, trigger(eod.getIfAvailable()));
        poller.ifAvailable(p -> p.setInstrumentClosedListener(run::onInstrumentClosed));
        testReset.ifAvailable(reset -> reset.setEndOfDayRun(run));
        log.info("End of day: trigger {}, settlement {}", run.trigger(),
                settlement == null ? "not configured" : "configured");
        return run;
    }

    /// Runs a missed end of day once the venue has started (ADR-040 "Catch up").
    ///
    /// @param endOfDayRun the end-of-day run
    /// @return the start-up hook
    @Bean
    public ApplicationRunner endOfDayCatchUp(final EndOfDayRun endOfDayRun) {
        return args -> endOfDayRun.catchUp();
    }

    /// Where the ledger is kept.
    ///
    /// @param eod end-of-day properties, or `null`
    /// @param persistence persistence properties, or `null`
    /// @return the directory, or `null` for in memory
    static @Nullable Path stateDirectory(final @Nullable EodProperties eod,
            final @Nullable PersistenceProperties persistence) {
        if (eod != null && eod.stateDir() != null && !eod.stateDir().isBlank()) {
            return Path.of(eod.stateDir());
        }
        if (persistence != null && persistence.enabled() && persistence.snapshotPath() != null
                && !persistence.snapshotPath().isBlank()) {
            return Path.of(persistence.snapshotPath()).toAbsolutePath().resolveSibling("end-of-day");
        }
        return null;
    }

    /// `market.eod.trigger`: `SCHEDULE` (default) or `MANUAL`.
    ///
    /// @param eod end-of-day properties, or `null`
    /// @return the trigger
    /// @throws IllegalStateException if the value is neither
    static EndOfDayRun.Trigger trigger(final @Nullable EodProperties eod) {
        if (eod == null || eod.trigger() == null || eod.trigger().isBlank()) {
            return EndOfDayRun.Trigger.SCHEDULE;
        }
        try {
            return EndOfDayRun.Trigger.valueOf(eod.trigger().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "market.eod.trigger: '" + eod.trigger() + "' is not SCHEDULE or MANUAL", e);
        }
    }
}
