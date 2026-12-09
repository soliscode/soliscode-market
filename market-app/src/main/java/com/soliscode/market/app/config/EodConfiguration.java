/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.BustEventListener;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig;
import com.soliscode.market.cluster.RfqClusterMember;
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.CsvSettlementFormat;
import com.soliscode.market.eod.DayEnds;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.eod.EodMetrics;
import com.soliscode.market.eod.EodProcessor;
import com.soliscode.market.eod.SettlementFormat;
import com.soliscode.market.eod.SettlementPositionAccumulator;
import com.soliscode.market.eod.TradeDates;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.RfqTradeListener;

/// Wires the EOD settlement pipeline.
///
/// Active only when `market.eod.output-dir` is set.
///
/// **Where settlement reads the day's trades** (T-0246, T-0599). Each source's dates are found from its own day-end
/// records ([DayEnds], ADR 062): nothing is saved but the settlement files.
///
/// - **On a matching cluster** (`market.transport.matching-channel.type=CLUSTER`): one source for each shard, read
///   from a member's recording of the shard's output ([ClusterSettlementSources]), each fill with the account,
///   instrument and side the engine wrote into it.
/// - **Off a cluster:** the matching event log where persistence is enabled ([SettlementEventLog], joined with the
///   session layer's order context), else the events the session layer receives, kept in memory
///   ([InProcessSettlementCapture]).
/// - **The RFQ trades:** on RFQ's cluster, RFQ's recorded output, read from its first record ([RfqSettlementRecords],
///   T-0617); in Topology A, the legs the RFQ response poller reads, kept in memory.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.eod.output-dir")
public class EodConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(EodConfiguration.class);
    private static final int SHARD = 0;

    /// Creates EOD configuration.
    public EodConfiguration() {}

    /// Creates the EOD metrics collector.
    ///
    /// @return EOD metrics
    @Bean
    public EodMetrics eodMetrics() {
        return new EodMetrics(true);
    }

    /// Creates the business calendar for settlement dates: its business days are the trading
    /// days of the venue's trading calendar (ADR-040).
    ///
    /// @param tradingCalendar the venue's trading calendar
    /// @return business calendar
    @Bean
    public BusinessCalendar businessCalendar(final TradingCalendar tradingCalendar) {
        return new BusinessCalendar(tradingCalendar);
    }

    /// Creates the CSV settlement output format.
    ///
    /// @return settlement format
    @Bean
    public SettlementFormat settlementFormat() {
        return new CsvSettlementFormat();
    }

    /// Creates the settlement position accumulator.
    ///
    /// @return position accumulator
    @Bean
    public SettlementPositionAccumulator settlementPositionAccumulator() {
        return new SettlementPositionAccumulator();
    }

    /// One settlement source: its records and where its dates end.
    ///
    /// @param records the records
    /// @param dayEnds where its dates end
    record Source(SettlementRecords records, DayEnds dayEnds) {
    }

    /// Matching's settlement sources (T-0599): one for each shard on a matching cluster, one off it.
    ///
    /// @param sources the sources, by shard
    /// @param cluster the cluster's readers, on a matching cluster
    record MatchingSources(List<Source> sources, @Nullable ClusterSettlementSources cluster) {
    }

    /// Where settlement reads the venue's fills, busts and corrections (T-0246, T-0599): each shard's output
    /// recording on a matching cluster; else the matching event log where persistence is enabled, or the matching
    /// event stream, kept in memory as the session layer receives it.
    ///
    /// @param environment the matching channel's type and shards, and settlement's settings
    /// @param persistence persistence properties
    /// @param orderContextStore the order contexts, which give each fill its account, instrument and side off a
    ///        cluster
    /// @param poller the outbound-event poller, which the in-memory capture listens to
    /// @param matchingCluster the matching cluster's channel, on a cluster
    /// @param calendar the venue's business days
    /// @param testReset the test reset, where it is enabled: it starts settlement afresh
    /// @return the sources
    @Bean(destroyMethod = "")
    MatchingSources matchingSettlementSources(final Environment environment,
            final ObjectProvider<PersistenceProperties> persistence,
            final OrderContextStore orderContextStore,
            final ObjectProvider<ArtioOutboundEventPoller> poller,
            final ObjectProvider<MatchingChannelCluster> matchingCluster,
            final BusinessCalendar calendar,
            final ObjectProvider<TestResetService> testReset) {
        List<Source> sources = new ArrayList<>();
        ClusterSettlementSources cluster = null;
        MatchingChannelCluster channel = isCluster(environment) ? matchingCluster.getIfAvailable() : null;
        if (channel != null) {
            // T-0599 (review of the branch): gateway 1, whose run starts the sources, reads their settings now, so a
            // missing replay endpoint stops its start; another gateway never starts them and needs none.
            String aeronDirectory = channel.aeron().context().aeronDirectoryName();
            java.util.function.Supplier<com.soliscode.market.aggregation.OutputFollower.Settings> settings =
                    () -> ClusterSettlementSources.settings(environment, aeronDirectory);
            if (channel.settings().producerId() == 1) {
                com.soliscode.market.aggregation.OutputFollower.Settings read = settings.get();
                settings = () -> read;
            }
            cluster = new ClusterSettlementSources(matchingShards(environment), settings, calendar);
            for (final ShardSettlementRecords shard : cluster.shards()) {
                sources.add(new Source(shard, shard.dayEnds()));
            }
            LOG.info("Settlement reads each of the {} shards' output from its recording", sources.size());
        } else {
            Path eventLog = eventLogDirectory(persistence.getIfAvailable());
            SettlementRecords records;
            if (eventLog != null) {
                records = new SettlementEventLog(eventLog, orderContextStore);
                LOG.info("Settlement reads the matching event log in {}", eventLog);
            } else {
                InProcessSettlementCapture capture = new InProcessSettlementCapture(orderContextStore);
                poller.ifAvailable(p -> p.setExecutionListener(capture));
                records = capture;
                LOG.info("Settlement reads the matching event stream, kept in memory (no persistence)");
            }
            sources.add(new Source(records, new RecordDayEnds(records, calendar)));
        }
        MatchingSources matching = new MatchingSources(List.copyOf(sources), cluster);
        testReset.ifAvailable(reset -> reset.setSettlementReset(
                () -> matching.sources().forEach(EodConfiguration::startAfresh)));
        return matching;
    }

    /// T-0307 (ADR 049): the RFQ trades' settlement source, where the RFQ response poller runs here. T-0617 (ADR 067,
    /// section 5): a gateway of RFQ's cluster reads RFQ's output from its first record, on a thread of its own
    /// started with the matching shards' sources (only where the end of day runs: gateway 1); Topology A keeps the
    /// legs and markers its poller reads, in memory. Its dates are found from its markers (T-0599).
    ///
    /// @param beans the bean definitions (whether the RFQ response poller runs here)
    /// @param orderContextStore the order contexts (the in-memory capture's, unused for RFQ)
    /// @param calendar the venue's business days
    /// @param testReset the test reset, where it is enabled
    /// @param environment the settings: RFQ's mode
    /// @param rfqCluster RFQ's cluster as a gateway sees it
    /// @param rfqMember this process's member of RFQ's cluster (`LOCAL`): its media driver
    /// @param rfqDriver an orchestrated gateway's media driver for RFQ's cluster (`REMOTE`)
    /// @return the source; `null` parts where RFQ does not run
    @Bean
    RfqSettlementSource rfqSettlementSource(final ListableBeanFactory beans, final OrderContextStore orderContextStore,
            final BusinessCalendar calendar, final ObjectProvider<TestResetService> testReset,
            final Environment environment, final ObjectProvider<RfqClusterSettings> rfqCluster,
            final ObjectProvider<RfqClusterMember> rfqMember, final ObjectProvider<RfqClientDriver> rfqDriver) {
        // Whether the RFQ engine runs here, from the bean definitions: creating its poller now would
        // bring its beans forward, before the configuration database is migrated.
        if (beans.getBeanNamesForType(ArtioRfqResponsePoller.class, false, false).length == 0) {
            return new RfqSettlementSource(null);
        }
        if (RfqClusterSettings.modeOf(environment).clustered()) {
            RfqSettlementRecords records = RfqSettlementRecords.ofOutput(() -> RfqOutputEvents.settings(
                    rfqCluster.getObject(), RfqClusterConfiguration.aeronDirectory(rfqMember, rfqDriver)), calendar);
            LOG.info("Settlement reads the RFQ trades from RFQ's output once the end of day starts");
            Source source = new Source(records, records.dayEnds());
            testReset.ifAvailable(reset -> reset.addSettlementReset(() -> startAfresh(source)));
            return new RfqSettlementSource(source);
        }
        LOG.info("Settlement keeps the RFQ trades in memory, from the RFQ response poller");
        SettlementRecords records = new InProcessSettlementCapture(orderContextStore);
        Source source = new Source(records, new RecordDayEnds(records, calendar));
        testReset.ifAvailable(reset -> reset.addSettlementReset(() -> startAfresh(source)));
        return new RfqSettlementSource(source);
    }

    /// T-0307: once every bean is made, the in-memory RFQ settlement capture (no persistence) listens
    /// to the RFQ response poller: each leg and cut, before logons are taken.
    ///
    /// @param rfqSettlement the RFQ settlement source
    /// @param rfqPoller the RFQ response poller, where RFQ runs
    /// @return the hook
    @Bean
    SmartInitializingSingleton rfqSettlementCaptureWiring(final RfqSettlementSource rfqSettlement,
            final ObjectProvider<ArtioRfqResponsePoller> rfqPoller) {
        return () -> {
            Source source = rfqSettlement.source();
            if (source != null && source.records() instanceof InProcessSettlementCapture capture) {
                ArtioRfqResponsePoller poller = rfqPoller.getIfAvailable();
                if (poller != null) {
                    poller.addTradeListener(new RfqTradeListener() {
                        @Override
                        public void onJournaled(final RfqEvent event, final long position) {
                            capture.acceptRfq(event);
                        }
                    });
                }
            }
        };
    }

    /// T-0307: the RFQ trades' settlement source, `null` where RFQ does not run.
    ///
    /// @param source the records and their day ends
    record RfqSettlementSource(@Nullable Source source) {

        /// T-0523 (ADR 061, section 3): the latest date of any RFQ marker, which keeps the RFQ cuts in date order.
        /// T-0617 (ADR 067, section 6): on RFQ's cluster only once the source has read RFQ's output to its end;
        /// Topology A's in-memory capture is always caught up.
        ///
        /// @return the date, `yyyymmdd`, 0 if there is none (or RFQ does not run), or
        ///         [RfqSettlementRecords#NOT_CAUGHT_UP]
        long latestMarkerDate() {
            Source held = source;
            if (held == null) {
                return 0L;
            }
            if (held.records() instanceof InProcessSettlementCapture capture) {
                return capture.highestCut(); // it lets go of the records a settled date read
            }
            if (held.records() instanceof RfqSettlementRecords output) {
                return output.latestMarkerDate();
            }
            long latest = 0L;
            try (SettlementRecordReader reader = held.records().openAfter(0L)) {
                while (reader.next()) {
                    if (reader.kind() == SettlementRecordReader.CUT) {
                        latest = Math.max(latest, reader.price());
                    }
                }
            }
            return latest;
        }

        /// T-0617 (ADR 067, section 5): RFQ's output's records, where settlement reads them.
        ///
        /// @return the records, or `null`
        @Nullable RfqSettlementRecords output() {
            Source held = source;
            return held != null && held.records() instanceof RfqSettlementRecords output ? output : null;
        }
    }

    /// Closes what settlement reads, when the venue stops.
    ///
    /// @param matching matching's settlement sources
    /// @param rfq the RFQ trades' settlement source (T-0617: its reader of RFQ's output)
    /// @return the hook
    @Bean
    DisposableBean settlementRecordsCloser(final MatchingSources matching, final RfqSettlementSource rfq) {
        return () -> {
            RfqSettlementRecords output = rfq.output();
            if (output != null) {
                output.close();
            }
            ClusterSettlementSources cluster = matching.cluster();
            if (cluster != null) {
                cluster.close();
            }
            for (final Source source : matching.sources()) {
                if (source.records() instanceof SettlementEventLog eventLog) {
                    eventLog.close();
                }
            }
        };
    }

    /// Creates the EOD processor that drives settlement file generation: every shard's source, then the RFQ trades'.
    ///
    /// @param matching matching's settlement sources
    /// @param settlementPositionAccumulator position accumulator
    /// @param settlementFormat output format
    /// @param eod end-of-day properties
    /// @param eodMetrics metrics collector
    /// @param businessCalendar the calendar settlement dates are counted on
    /// @param instruments the instruments: their symbols and settlement lags
    /// @param rfqSettlement the RFQ trades' settlement source (T-0307)
    /// @param tradingCalendar the venue's trading calendar (the sources' dates)
    /// @param tradingSessions the venue's zone
    /// @param venueClock the venue clock
    /// @param shardDays each shard's date, for the first settled date (T-0599: what a shard's source lets go of)
    /// @param testReset the test reset, where it is enabled: the processor forgets what it released
    /// @return EOD processor
    @Bean
    public EodProcessor eodProcessor(
            final MatchingSources matching,
            final SettlementPositionAccumulator settlementPositionAccumulator,
            final SettlementFormat settlementFormat,
            final EodProperties eod,
            final EodMetrics eodMetrics,
            final BusinessCalendar businessCalendar,
            final InstrumentsProperties instruments,
            final RfqSettlementSource rfqSettlement,
            final TradingCalendar tradingCalendar,
            final TradingSessions tradingSessions,
            final VenueClock venueClock,
            final ShardDays shardDays,
            final ObjectProvider<TestResetService> testReset) {
        Path outputDir = resolveOutputDir(eod);
        Map<Integer, Integer> lagDays = settlementLagDays(instruments);
        Map<Integer, String> symbols = symbols(instruments);
        Set<Integer> continuous = SettlementModes.continuousInstruments(eod.settlementMode(), instruments);
        Source first = matching.sources().get(0);
        EodProcessor processor = new EodProcessor(
                newEventSource(first, tradingCalendar, tradingSessions, venueClock),
                first.dayEnds(),
                settlementPositionAccumulator,
                settlementFormat,
                outputDir,
                eodMetrics,
                businessCalendar,
                instrumentId -> lagDays.getOrDefault(instrumentId, InstrumentConfig.DEFAULT_SETTLEMENT_LAG_DAYS),
                instrumentId -> symbols.getOrDefault(instrumentId, ""),
                SHARD,
                // T-0253: these are settled on the date each fill matures.
                continuous);
        // T-0271: the in-memory records go once no end-of-day run reads them again.
        processor.onRelease(position -> release(first.records(), position), maxContinuousLag(lagDays, continuous));
        letGoAsRead(processor, 0, first, shardDays);
        // T-0599 (ADR 062, section 2): every other shard's records, in the same files, to their own day ends.
        for (int shard = 1; shard < matching.sources().size(); shard++) {
            Source other = matching.sources().get(shard);
            int index = processor.addSource(newEventSource(other, tradingCalendar, tradingSessions, venueClock),
                    other.dayEnds());
            processor.onRelease(index, position -> release(other.records(), position));
            letGoAsRead(processor, index, other, shardDays);
        }
        // T-0307 (ADR 049): the RFQ trades, in the same files, to their own day ends.
        Source rfq = rfqSettlement.source();
        if (rfq != null) {
            int index = processor.addSource(newEventSource(rfq, tradingCalendar, tradingSessions, venueClock),
                    rfq.dayEnds());
            processor.onRelease(index, position -> release(rfq.records(), position));
            letGoAsRead(processor, index, rfq, shardDays); // T-0617: RFQ's output's records, as dates are settled
        }
        // T-0599 (review of the branch): with the records, the processor forgets what it released.
        testReset.ifAvailable(reset -> reset.addSettlementReset(processor::startAfresh));
        return processor;
    }

    /// T-0599 (ADR 062, section 2): a shard's source on a cluster lets go, at each day-end record it reads, of what
    /// no settlement reads again.
    /// T-0617 (ADR 067, section 5): RFQ's source on RFQ's cluster too, at each marker it reads.
    static void letGoAsRead(final EodProcessor processor, final int index, final Source source,
            final ShardDays shardDays) {
        java.util.function.Function<LocalDate, Long> rule = firstDate -> {
            LocalDate firstSettled = shardDays.firstSettled();
            return firstSettled == null ? 0L : processor.letGoBefore(index, firstDate, firstSettled);
        };
        if (source.records() instanceof ShardSettlementRecords shard) {
            shard.letGoWith(rule);
        } else if (source.records() instanceof RfqSettlementRecords output) {
            output.letGoWith(rule);
        }
    }

    /// T-0271: the longest settlement lag of the instruments settled continuously, after which no
    /// end-of-day run reads a record again.
    ///
    /// @param lagDays each instrument's settlement lag
    /// @param continuous the instruments settled continuously
    /// @return the lag in days, 0 when none is
    static int maxContinuousLag(final Map<Integer, Integer> lagDays, final Set<Integer> continuous) {
        int maxLag = 0;
        for (final Map.Entry<Integer, Integer> lag : lagDays.entrySet()) {
            if (continuous.contains(lag.getKey())) {
                maxLag = Math.max(maxLag, lag.getValue());
            }
        }
        return maxLag;
    }

    /// T-0271: the in-memory records up to a position go, once no end-of-day run reads them again;
    /// the event log keeps its own.
    ///
    /// @param records the records
    /// @param position the position
    static void release(final SettlementRecords records, final long position) {
        if (records instanceof InProcessSettlementCapture capture) {
            capture.release(position);
        } else if (records instanceof ShardSettlementRecords shard) {
            shard.release(position);
        } else if (records instanceof RfqSettlementRecords output) {
            output.release(position);
        }
    }

    /// The settlement of a business date for the end-of-day run (T-0247, T-0599): once every source has the record
    /// that ends the date.
    ///
    /// @param eodProcessor EOD processor
    /// @param eod end-of-day properties: how long to wait (`market.eod.close-timeout`, ADR 062 section 2)
    /// @return EOD controller
    @Bean
    public EodController eodController(final EodProcessor eodProcessor, final EodProperties eod) {
        return new EodController(eodProcessor, eod.closeTimeoutOrDefault());
    }

    /// Whether the matching channel is the matching cluster.
    ///
    /// @param environment the settings
    /// @return `true` with `market.transport.matching-channel.type=CLUSTER`
    static boolean isCluster(final Environment environment) {
        return "CLUSTER".equalsIgnoreCase(environment.getProperty("market.transport.matching-channel.type", ""));
    }

    /// T-0247: the matching shards: the cluster's shards with the matching cluster
    /// (`market.transport.matching-channel.type=CLUSTER`), else one.
    ///
    /// @param environment the settings
    /// @return the number of shards
    static int matchingShards(final Environment environment) {
        return isCluster(environment)
                ? environment.getProperty("market.transport.matching-channel.cluster.shards", Integer.class, 1) : 1;
    }

    /// Wires the post-settlement bust notification path: when `AdminCommandProcessor`
    /// processes a BUST_TRADE command after the settlement file for the day has been
    /// written, it fires this listener, which delegates to `EodProcessor.handlePostSnapshotBust`.
    ///
    /// @param adminCommandProcessor matching-layer admin processor
    /// @param eodProcessor EOD processor that writes the corrections file
    /// @return the wired listener (kept as a bean for test introspection)
    @Bean
    public BustEventListener eodBustBridge(
            final AdminCommandProcessor adminCommandProcessor,
            final EodProcessor eodProcessor) {
        BustEventListener listener = (fillId, fillPrice, fillQty) -> {
            LocalDate date = eodProcessor.lastSettledDate();
            if (date != null) {
                eodProcessor.handlePostSnapshotBust(
                        new BustEvent(0L, fillId, 0, 0, 0, fillPrice, fillQty),
                        date);
            }
        };
        adminCommandProcessor.setBustEventListener(listener);
        return listener;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// A source whose fills are dated by its day-end records: a fill after the last one belongs to the open
    /// business date, which is today, or the trading day after the last date ended if that is later (trading that
    /// follows an early end of day).
    private static EodEventSource newEventSource(final Source source, final TradingCalendar calendar,
            final TradingSessions sessions, final VenueClock venueClock) {
        return new SettlementEventSource(source.records(), () -> {
            NavigableMap<LocalDate, Long> firsts = source.dayEnds().firstDates();
            LocalDate open = venueClock.instant().atZone(sessions.zone()).toLocalDate();
            if (!firsts.isEmpty() && !firsts.lastKey().isBefore(open)) {
                open = calendar.nextTradingDay(firsts.lastKey());
            }
            return TradeDates.of(firsts, open);
        });
    }

    /// For the reset between system tests: the records held now, which belong to the tests before, are no longer
    /// read, and their day ends are forgotten.
    private static void startAfresh(final Source source) {
        source.records().reset();
        if (source.dayEnds() instanceof RecordDayEnds recorded) {
            recorded.reset();
        }
    }

    /// The matching event log's directory, where this process can read it.
    static @Nullable Path eventLogDirectory(final @Nullable PersistenceProperties persistence) {
        if (persistence == null || !persistence.enabled() || persistence.eventLogPath() == null
                || persistence.eventLogPath().isBlank()) {
            return null;
        }
        return Path.of(persistence.eventLogPath());
    }

    private static Map<Integer, Integer> settlementLagDays(final InstrumentsProperties instruments) {
        Map<Integer, Integer> lagDays = new HashMap<>();
        if (instruments.instruments() != null) {
            for (final InstrumentConfig instrument : instruments.instruments()) {
                lagDays.put(instrument.id(), instrument.settlementLagDays());
            }
        }
        return lagDays;
    }

    private static Map<Integer, String> symbols(final InstrumentsProperties instruments) {
        Map<Integer, String> symbols = new HashMap<>();
        if (instruments.instruments() != null) {
            for (final InstrumentConfig instrument : instruments.instruments()) {
                symbols.put(instrument.id(), instrument.symbol());
            }
        }
        return symbols;
    }

    static Path resolveOutputDir(final EodProperties eod) {
        if (eod.outputDir() != null) {
            return Path.of(eod.outputDir());
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "market-eod");
    }
}
