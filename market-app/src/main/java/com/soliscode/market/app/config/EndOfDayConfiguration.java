/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.cluster.ShardedClusterTransport;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.MutableRfqCommand;
import com.soliscode.market.session.RfqCommandOutbox;

/// Wires the venue's end of day (T-0238, ADR-040 decision 5) in the session layer's process: the run,
/// its triggers, and (T-0523, ADR 061) the venue command sender and the view of each shard's date, which
/// the shards' `DAY_CLOSED` records keep (no process saves a date).
///
/// The run does not depend on settlement being configured (`market.eod.output-dir`): the close is sent and
/// the daily counters are reset at each shard's close either way.
@Configuration
@Profile("session-active")
public class EndOfDayConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(EndOfDayConfiguration.class);

    /// Creates the end-of-day configuration.
    public EndOfDayConfiguration() {}

    /// T-0523 (ADR 061, section 1): the one place in the gateway that sends a venue command. On a matching
    /// cluster it numbers them with the gateway's producer and queues them for each shard; off one it sends
    /// them at once.
    ///
    /// @param matchingTransport the session-side matching transport
    /// @param matchingCluster the matching cluster's channel, where the matching channel is one
    /// @param venueClock the venue clock
    /// @param environment the settings: T-0617, whether RFQ runs on a cluster, whose take-up RFQ's cuts wait for
    /// @return the sender
    @Bean(destroyMethod = "stop")
    public VenueCommandSender venueCommandSender(final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final ObjectProvider<MatchingChannelCluster> matchingCluster, final VenueClock venueClock,
            final Environment environment) {
        VenueCommandSender sender = sender(matchingTransport, matchingCluster.getIfAvailable(), venueClock);
        // T-0617 (ADR 067, section 6): a gateway of RFQ's cluster sends no RFQ cut before RFQ's output is taken up
        RfqClusterSettings.Mode mode = RfqClusterSettings.modeOf(environment);
        if (environment.getProperty("market.rfq.enabled", Boolean.class, Boolean.FALSE)
                && (mode == RfqClusterSettings.Mode.LOCAL || mode == RfqClusterSettings.Mode.REMOTE)) {
            sender.expectRfqTakeUp();
        }
        return sender;
    }

    private static VenueCommandSender sender(final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final @Nullable MatchingChannelCluster cluster, final VenueClock venueClock) {
        if (cluster == null) {
            return VenueCommandSender.direct(matchingTransport, venueClock.instant().toEpochMilli());
        }
        // Every matching cluster, one shard too: its shards check the venue marks (review of T-0523).
        List<ClusterSessionTransport> shards = cluster.shardTransports();
        return VenueCommandSender.cluster(cluster.settings().producerId(), new VenueCommandSender.Shards() {
            @Override
            public int count() {
                return shards.size();
            }

            @Override
            public int offer(final int shard, final MatchingCommand command) {
                return shards.get(shard).offer(command);
            }
        });
    }

    /// T-0523 (ADR 061, section 3): what the end-of-day run knows of each shard's business date.
    ///
    /// @param venueCommandSender how many shards a venue command reaches
    /// @return the view
    @Bean
    public ShardDays shardDays(final VenueCommandSender venueCommandSender) {
        return new ShardDays(venueCommandSender.shardCount());
    }

    /// The end-of-day run, told of each instrument's close by the outbound-event poller.
    ///
    /// @param matchingTransport the session-side matching transport
    /// @param dailyVolumeStore the daily volume counters, reset at each shard's close
    /// @param instrumentsProps the venue's instruments
    /// @param tradingSessions the schedules and the trading calendar
    /// @param venueClock the venue clock
    /// @param venueCommandSender sends the close to every shard
    /// @param shardDays what the run knows of each shard's date
    /// @param eodController settlement, where it is configured
    /// @param eod end-of-day properties (`market.eod.trigger`)
    /// @param poller the outbound-event poller, which reports each instrument's close
    /// @param testReset the test reset, where it is enabled: it starts end of day afresh
    /// @param beans the bean definitions: whether the RFQ engine runs here (T-0307)
    /// @param rfqVenueCommands the venue's outbox to the RFQ engine (T-0307; ADR 065: never dropped)
    /// @param matchingCluster the matching cluster's channel, where the matching channel is one (T-0522)
    /// @param rfqLatest the RFQ source's latest marker date, where RFQ runs (T-0523)
    /// @param matchingSources matching's settlement sources, where settlement is configured (T-0599)
    /// @return the end-of-day run
    @Bean(destroyMethod = "stop")
    public EndOfDayRun endOfDayRun(
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final DailyVolumeStore dailyVolumeStore,
            final InstrumentsProperties instrumentsProps,
            final TradingSessions tradingSessions,
            final VenueClock venueClock,
            final VenueCommandSender venueCommandSender,
            final ShardDays shardDays,
            final ObjectProvider<EodController> eodController,
            final ObjectProvider<EodProperties> eod,
            final ObjectProvider<ArtioOutboundEventPoller> poller,
            final ObjectProvider<TestResetService> testReset,
            final ListableBeanFactory beans,
            final ObjectProvider<RfqCommandOutbox> rfqVenueCommands,
            final ObjectProvider<MatchingChannelCluster> matchingCluster,
            final ObjectProvider<EodConfiguration.RfqSettlementSource> rfqLatest,
            final ObjectProvider<EodConfiguration.MatchingSources> matchingSources) {
        List<Integer> instrumentIds = instrumentIds(instrumentsProps);
        EodController controller = eodController.getIfAvailable();
        EndOfDayRun.Settlement settlement = controller == null ? null
                : settlement(controller, matchingSources, rfqLatest);
        EodProperties properties = eod.getIfAvailable();
        EndOfDayRun.Trigger trigger = trigger(properties);
        EndOfDayRun run = new EndOfDayRun(matchingTransport, venueCommandSender, shardDays, instrumentIds,
                tradingSessions, venueClock, settlement, trigger, adminCutTime(properties, trigger),
                properties == null ? EodProperties.DEFAULT_CLOSE_TIMEOUT : properties.closeTimeoutOrDefault());
        poller.ifAvailable(p -> p.setInstrumentClosedListener(run::onInstrumentClosed));
        // T-0523 (ADR 061, sections 3 and 4): every shard's answer to a close tells the run where the shard
        // is, and a close resets the daily volumes of the shard's instruments, here as in the replica.
        MatchingChannelCluster cluster = matchingCluster.getIfAvailable();
        Optional<ShardedClusterTransport> sharded = cluster == null ? Optional.empty() : cluster.sharded();
        poller.ifAvailable(p -> p.setDayClosedListener((shard, event) -> {
            shardDays.onDayClosed(shard, event);
            if (DayClose.endsDay(event.execType())) {
                if (sharded.isPresent()) {
                    ShardedClusterTransport routes = sharded.get();
                    dailyVolumeStore.resetInstruments(instrument -> routes.shardOf(instrument) == shard);
                } else {
                    dailyVolumeStore.resetAll();
                }
            }
        }));
        // T-0522 (ADR 057, section 5): on a matching cluster gateway 1 sends the close; the others follow
        // the shards' records.
        if (cluster != null && cluster.settings().producerId() != 1) {
            run.follow();
        }
        // T-0307 (ADR 049): where the RFQ engine runs, the end of each day is cut in its journal too.
        // Whether RFQ runs here (its engine, or T-0614 its gateway to RFQ's cluster), from the bean definitions
        // (creating them now would bring their beans forward, before the configuration database is migrated); its
        // transport when the cut is sent.
        if (beans.getBeanNamesForType(RfqCommandOutbox.class, false, false).length > 0) {
            // T-0617 (ADR 067, section 6): each cut with a new venue command id, held until the take-ups have run
            run.setRfqCut(date -> venueCommandSender.sendRfq(id -> sendRfqCut(rfqVenueCommands.getIfAvailable(), date,
                    id)));
            run.setRfqLatestMarker(() -> {
                EodConfiguration.RfqSettlementSource latest = rfqLatest.getIfAvailable();
                return latest == null ? 0L : latest.latestMarkerDate();
            });
        }
        testReset.ifAvailable(reset -> reset.setEndOfDayRun(run));
        LOG.info("End of day: trigger {}{}, settlement {}", run.trigger(), cutDescription(properties, trigger),
                settlement == null ? "not configured" : "configured");
        return run;
    }

    /// Settlement as the run uses it (T-0599: with the first settled date, and on a matching cluster the shards'
    /// recordings started at the run's start-up; T-0617: and RFQ's output on RFQ's cluster).
    private static EndOfDayRun.Settlement settlement(final EodController controller,
            final ObjectProvider<EodConfiguration.MatchingSources> matchingSources,
            final ObjectProvider<EodConfiguration.RfqSettlementSource> rfqSource) {
        return new EndOfDayRun.Settlement() {
            @Override
            public void settle(final LocalDate businessDate, final LocalDate firstSettled) {
                controller.settle(businessDate, firstSettled);
            }

            @Override
            public boolean isSettled(final LocalDate businessDate, final LocalDate firstSettled) {
                return controller.isSettled(businessDate, firstSettled);
            }

            @Override
            public void start(final Runnable caughtUp) {
                startSources(matchingSources.getIfAvailable(), rfqSource.getIfAvailable(), caughtUp);
            }
        };
    }

    /// T-0599 (ADR 062, section 2): on a matching cluster, settlement reads every shard's recording; T-0617 (ADR 067,
    /// section 5): on RFQ's cluster, RFQ's output, started with them.
    ///
    /// @param sources matching's sources, where settlement is configured
    /// @param rfq RFQ's source
    /// @param caughtUp called once every source started has caught up
    static void startSources(final EodConfiguration.@Nullable MatchingSources sources,
            final EodConfiguration.@Nullable RfqSettlementSource rfq, final Runnable caughtUp) {
        ClusterSettlementSources cluster = sources == null ? null : sources.cluster();
        RfqSettlementRecords output = rfq == null ? null : rfq.output();
        startEach(cluster == null ? null : cluster::start, output == null ? null : output::start, caughtUp);
    }

    /// T-0617: starts the matching shards' sources and RFQ's, either absent; `caughtUp` once every one started has
    /// caught up.
    ///
    /// @param shards starts the shards' sources, or `null`
    /// @param rfq starts RFQ's, or `null`
    /// @param caughtUp called once
    static void startEach(final java.util.function.@Nullable Consumer<Runnable> shards,
            final java.util.function.@Nullable Consumer<Runnable> rfq, final Runnable caughtUp) {
        java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger(
                (shards == null ? 0 : 1) + (rfq == null ? 0 : 1));
        Runnable each = () -> {
            if (left.decrementAndGet() == 0) {
                caughtUp.run();
            }
        };
        if (shards != null) {
            shards.accept(each);
        }
        if (rfq != null) {
            rfq.accept(each);
        }
    }

    /// The venue's instrument ids.
    ///
    /// @param instrumentsProps the instruments' settings
    /// @return the ids, in their order
    static List<Integer> instrumentIds(final InstrumentsProperties instrumentsProps) {
        return instrumentsProps.instruments() == null ? List.of()
                : instrumentsProps.instruments().stream().map(InstrumentsProperties.InstrumentConfig::id).toList();
    }

    /// T-0307 (ADR 049): sends the RFQ engine the end of a business date. ADR 065 (section 2): a full queue
    /// keeps it, to be offered again, so it is taken. T-0617 (ADR 067, section 6): with its venue command id, in
    /// `rfqId`, which RFQ's cluster admits once.
    ///
    /// @param rfq the venue's outbox to the RFQ engine, or `null` where it is not made
    /// @param date the business date, as the cut's quantity
    /// @param id the cut's venue command id
    /// @return whether it was sent (or kept)
    static boolean sendRfqCut(final @Nullable RfqCommandOutbox rfq, final long date, final long id) {
        return rfq != null && rfq.send(new MutableRfqCommand()
                .commandType(RfqCommandType.EOD_CUT.wireValue()).quantity(date).rfqId(id));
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
    /// @param matchingCluster the matching cluster's channel, where the matching channel is one
    /// @return the start-up hook
    @Bean
    public ApplicationRunner endOfDayCatchUp(final EndOfDayRun endOfDayRun,
            final ObjectProvider<MatchingChannelCluster> matchingCluster) {
        // T-0523: on a matching cluster the start-up follows the gateway's read-back (a spare sends nothing)
        return args -> {
            if (matchingCluster.getIfAvailable() == null) {
                endOfDayRun.catchUp();
            }
        };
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
