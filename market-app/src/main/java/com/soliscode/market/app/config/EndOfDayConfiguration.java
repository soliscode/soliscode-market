/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.rfq.RfqEngine;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.MutableRfqCommand;

/// Wires the venue's end of day (T-0238, ADR-040 decision 5) in the session layer's process:
/// the run, the record of the last completed business date, and its three triggers.
///
/// The run does not depend on settlement being configured (`market.eod.output-dir`): Day
/// orders are cancelled and the daily counters reset either way.
@Configuration
@Profile("session-active")
public class EndOfDayConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(EndOfDayConfiguration.class);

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
            LOG.info("End of day: no state directory; the last completed business date is kept in memory");
        } else {
            LOG.info("End of day: the last completed business date is kept in {}", directory);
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
    /// @param beans the bean definitions: whether the RFQ engine runs here (T-0307)
    /// @param rfqTransport the RFQ engine's inbound transport (T-0307)
    /// @param matchingCluster the matching cluster's channel, where the matching channel is one (T-0522)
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
            final ObjectProvider<TestResetService> testReset,
            final ListableBeanFactory beans,
            final ObjectProvider<Transport<RfqCommand, RfqEvent>> rfqTransport,
            final ObjectProvider<MatchingChannelCluster> matchingCluster) {
        List<Integer> instrumentIds = instrumentIds(instrumentsProps);
        EodController controller = eodController.getIfAvailable();
        Consumer<LocalDate> settlement = controller == null ? null : controller::settle;
        EndOfDayRun.Trigger trigger = trigger(eod.getIfAvailable());
        EndOfDayRun run = new EndOfDayRun(matchingTransport, dailyVolumeStore, instrumentIds, tradingSessions,
                venueClock, endOfDayLedger, settlement, trigger, adminCutTime(eod.getIfAvailable(), trigger));
        poller.ifAvailable(p -> p.setInstrumentClosedListener(run::onInstrumentClosed));
        // T-0522 (ADR 057, section 5): on a matching cluster gateway 1 sends the end of day; every
        // other gateway follows its cut.
        MatchingChannelCluster cluster = matchingCluster.getIfAvailable();
        if (cluster != null && cluster.settings().producerId() != 1) {
            run.follow();
            poller.ifAvailable(p -> p.setCutFollower(run::onCut));
        }
        // T-0307 (ADR 049): where the RFQ engine runs, the end of each day is cut in its journal too.
        // Whether the RFQ engine runs here, from the bean definitions (creating it now would bring its
        // beans forward, before the configuration database is migrated); its transport when the cut is sent.
        if (beans.getBeanNamesForType(RfqEngine.class, false, false).length > 0) {
            run.setRfqCut(date -> sendRfqCut(rfqTransport.getIfAvailable(), date));
        }
        testReset.ifAvailable(reset -> reset.setEndOfDayRun(run));
        LOG.info("End of day: trigger {}{}, settlement {}", run.trigger(),
                cutDescription(eod.getIfAvailable(), trigger),
                settlement == null ? "not configured" : "configured");
        return run;
    }

    /// The venue's instrument ids.
    ///
    /// @param instrumentsProps the instruments' settings
    /// @return the ids, in their order
    static List<Integer> instrumentIds(final InstrumentsProperties instrumentsProps) {
        return instrumentsProps.instruments() == null ? List.of()
                : instrumentsProps.instruments().stream().map(InstrumentsProperties.InstrumentConfig::id).toList();
    }

    /// T-0307 (ADR 049): sends the RFQ engine the end of a business date.
    ///
    /// @param rfq the RFQ engine's inbound transport, or `null` where it is not made
    /// @param date the business date, as the cut's quantity
    /// @return whether it was sent
    static boolean sendRfqCut(final @Nullable Transport<RfqCommand, RfqEvent> rfq, final long date) {
        return rfq != null && rfq.send(new MutableRfqCommand()
                .commandType(RfqCommandType.EOD_CUT.wireValue()).quantity(date));
    }

    /// The administrative cut's time, as the start-up line names it: empty with another trigger.
    ///
    /// @param eod end-of-day properties, or `null`
    /// @param trigger the trigger
    /// @return " at HH:mm", or ""
    static String cutDescription(final @Nullable EodProperties eod, final EndOfDayRun.Trigger trigger) {
        return trigger == EndOfDayRun.Trigger.ADMIN_CUT ? " at " + adminCutTime(eod, trigger) : "";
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

    /// `market.eod.trigger`: `SCHEDULE` (default), `MANUAL` or (T-0248) `ADMIN_CUT`.
    ///
    /// @param eod end-of-day properties, or `null`
    /// @return the trigger
    /// @throws IllegalStateException if the value is none of these
    static EndOfDayRun.Trigger trigger(final @Nullable EodProperties eod) {
        if (eod == null || eod.trigger() == null || eod.trigger().isBlank()) {
            return EndOfDayRun.Trigger.SCHEDULE;
        }
        try {
            return EndOfDayRun.Trigger.valueOf(eod.trigger().trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException(
                    "market.eod.trigger: '" + eod.trigger() + "' is not SCHEDULE, MANUAL or ADMIN_CUT", e);
        }
    }

    /// T-0248: `market.eod.admin-cut-time`, the administrative cut's time of day (`HH:mm`, in the
    /// venue's zone), which trigger `ADMIN_CUT` needs.
    ///
    /// @param eod end-of-day properties, or `null`
    /// @param trigger the trigger
    /// @return the time, or `null` with another trigger
    /// @throws IllegalStateException if the trigger is `ADMIN_CUT` and the time is missing or not `HH:mm`
    static @Nullable LocalTime adminCutTime(final @Nullable EodProperties eod, final EndOfDayRun.Trigger trigger) {
        if (trigger != EndOfDayRun.Trigger.ADMIN_CUT) {
            return null;
        }
        String value = eod == null ? null : eod.adminCutTime();
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("market.eod.admin-cut-time is required with market.eod.trigger: ADMIN_CUT "
                    + "(HH:mm in the venue's time zone)");
        }
        try {
            return LocalTime.parse(value.trim());
        } catch (final DateTimeParseException e) {
            throw new IllegalStateException("market.eod.admin-cut-time: '" + value + "' is not HH:mm", e);
        }
    }
}
