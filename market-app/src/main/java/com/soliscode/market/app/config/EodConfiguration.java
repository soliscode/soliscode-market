/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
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
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.CsvSettlementFormat;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.eod.EodMetrics;
import com.soliscode.market.eod.EodProcessor;
import com.soliscode.market.eod.EodWatermark;
import com.soliscode.market.eod.FileEodWatermark;
import com.soliscode.market.eod.InMemoryEodWatermark;
import com.soliscode.market.eod.SettlementFormat;
import com.soliscode.market.eod.SettlementPositionAccumulator;
import com.soliscode.market.eod.TradeDates;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.RfqTradeListener;

/// Wires the EOD settlement and day-reset pipeline.
///
/// Active only when `market.eod.output-dir` is set.
///
/// **Where settlement reads the day's trades** (T-0246). A matching event names an order and
/// nothing else about it, so settlement joins each fill, bust and correction with the session
/// layer's order context for its account, instrument and side. With persistence the events are
/// read from the matching event log ([SettlementEventLog]) and the cuts are files, so a restart
/// changes nothing. Without it they are the events the session layer receives, kept in memory
/// ([InProcessSettlementCapture]).
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.eod.output-dir")
public class EodConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(EodConfiguration.class);
    private static final int SHARD = 0;
    /// T-0307: the RFQ trades' cuts are kept as shard 15's, the shard the RFQ trade id reserves.
    private static final int RFQ_SHARD = 15;
    /// T-0247: how long the end-of-day run waits for its `EOD_CUT` marker to come back from matching.
    private static final Duration CUT_TIMEOUT = Duration.ofSeconds(30);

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

    /// The settlement cuts: files in the output directory where persistence is enabled, so that
    /// a restart finds them; in memory otherwise, like the fills they index.
    ///
    /// @param eod end-of-day properties
    /// @param persistence persistence properties
    /// @return the cuts
    @Bean
    public EodWatermark eodWatermark(final EodProperties eod,
            final ObjectProvider<PersistenceProperties> persistence) {
        if (eventLogDirectory(persistence.getIfAvailable()) != null) {
            return new FileEodWatermark(resolveOutputDir(eod), SHARD);
        }
        return new InMemoryEodWatermark();
    }

    /// Where settlement reads the venue's fills, busts and corrections (T-0246): the matching
    /// event log where persistence is enabled, and otherwise the matching event stream, kept in
    /// memory as the session layer receives it.
    ///
    /// @param persistence persistence properties
    /// @param orderContextStore the order contexts, which give each fill its account, instrument
    ///        and side
    /// @param poller the outbound-event poller, which the in-memory capture listens to
    /// @param eodWatermark the settlement cuts
    /// @param testReset the test reset, where it is enabled: it starts settlement afresh
    /// @return the settlement records
    @Bean(destroyMethod = "")
    SettlementRecords settlementRecords(
            final ObjectProvider<PersistenceProperties> persistence,
            final OrderContextStore orderContextStore,
            final ObjectProvider<ArtioOutboundEventPoller> poller,
            final EodWatermark eodWatermark,
            final ObjectProvider<TestResetService> testReset) {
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
        testReset.ifAvailable(reset -> reset.setSettlementReset(() -> startAfresh(records, eodWatermark)));
        return records;
    }

    /// T-0307 (ADR 049): the RFQ trades' settlement source, where the RFQ engine runs here: the RFQ
    /// event journal where it is on disk, else the legs and cuts the RFQ response poller reads, kept
    /// in memory; with its own cuts (shard 15's watermark files, or in memory). Its floor is recorded
    /// on the first start of this release, so that no RFQ trade journaled before it (with no
    /// account) is settled.
    ///
    /// @param rfqStores the RFQ stores, where RFQ runs
    /// @param beans the bean definitions (whether the RFQ response poller runs here)
    /// @param orderContextStore the order contexts (the in-memory capture's, unused for RFQ)
    /// @param eod end-of-day properties
    /// @param persistence persistence properties
    /// @param testReset the test reset, where it is enabled
    /// @return the source; its records are `null` where RFQ does not run
    @Bean
    RfqSettlementSource rfqSettlementSource(final ObjectProvider<RfqStores> rfqStores,
            final ListableBeanFactory beans, final OrderContextStore orderContextStore,
            final EodProperties eod, final ObjectProvider<PersistenceProperties> persistence,
            final ObjectProvider<TestResetService> testReset) {
        // Whether the RFQ engine runs here, from the bean definitions: creating its poller now would
        // bring its beans forward, before the configuration database is migrated.
        RfqStores stores = rfqStores.getIfAvailable();
        if (stores == null || beans.getBeanNamesForType(ArtioRfqResponsePoller.class, false, false).length == 0) {
            return new RfqSettlementSource(null, null);
        }
        SettlementRecords records = rfqSettlementRecords(stores, orderContextStore);
        EodWatermark watermark = rfqWatermark(eod, persistence.getIfAvailable());
        recordFloorIfNone(watermark, records);
        testReset.ifAvailable(reset -> reset.addSettlementReset(() -> {
            startAfresh(records, watermark);
            watermark.recordFloor(records.lastPosition());
        }));
        return new RfqSettlementSource(records, watermark);
    }

    /// T-0307: the RFQ trades' settlement records: the RFQ event journal where it is on disk, else the
    /// legs and cuts the RFQ response poller gives an in-memory capture ([#rfqSettlementCaptureWiring]).
    ///
    /// @param stores the RFQ stores
    /// @param orderContextStore the order contexts (the in-memory capture's)
    /// @return the records
    static SettlementRecords rfqSettlementRecords(final RfqStores stores, final OrderContextStore orderContextStore) {
        if (stores.isDurable()) {
            LOG.info("Settlement reads the RFQ event journal");
            return new RfqSettlementJournal(stores.journal());
        }
        LOG.info("Settlement keeps the RFQ trades in memory (no persistence)");
        return new InProcessSettlementCapture(orderContextStore);
    }

    /// T-0307: the RFQ trades' cuts: shard 15's watermark files where the event log is read, else in
    /// memory.
    ///
    /// @param eod end-of-day properties
    /// @param persistence persistence properties, where there are any
    /// @return the cuts
    static EodWatermark rfqWatermark(final EodProperties eod, final @Nullable PersistenceProperties persistence) {
        return eventLogDirectory(persistence) != null
                ? new FileEodWatermark(resolveOutputDir(eod), RFQ_SHARD) : new InMemoryEodWatermark();
    }

    /// T-0307: on the first start of this release, the RFQ trades' floor: no trade journaled before it
    /// is settled.
    ///
    /// @param watermark the RFQ trades' cuts
    /// @param records the RFQ trades' records
    static void recordFloorIfNone(final EodWatermark watermark, final SettlementRecords records) {
        if (!watermark.hasFloor()) {
            long floor = records.lastPosition();
            watermark.recordFloor(floor);
            LOG.info("Settlement of RFQ trades starts after position {} of the RFQ journal", floor);
        }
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
            if (rfqSettlement.records() instanceof InProcessSettlementCapture capture) {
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

    /// T-0307: the RFQ trades' settlement records and cuts, both `null` where RFQ does not run.
    ///
    /// @param records the records
    /// @param watermark the cuts
    record RfqSettlementSource(@Nullable SettlementRecords records, @Nullable EodWatermark watermark) {

        /// T-0523 (ADR 061, section 3): the latest date of any RFQ marker after the floor, which keeps the
        /// RFQ cuts in date order.
        ///
        /// @return the date, `yyyymmdd`, or 0 if there is none (or RFQ does not run)
        long latestMarkerDate() {
            SettlementRecords all = records;
            if (all == null) {
                return 0L;
            }
            if (all instanceof InProcessSettlementCapture capture) {
                return capture.highestCut(); // it lets go of the records a settled date read
            }
            long latest = 0L;
            long from = watermark == null ? 0L : watermark.floor();
            try (SettlementRecordReader reader = all.openAfter(from)) {
                while (reader.next()) {
                    if (reader.kind() == SettlementRecordReader.CUT) {
                        latest = Math.max(latest, reader.price());
                    }
                }
            }
            return latest;
        }
    }

    /// Closes the event log settlement reads, when the venue stops.
    ///
    /// @param settlementRecords the settlement records
    /// @return the hook
    @Bean
    DisposableBean settlementRecordsCloser(final SettlementRecords settlementRecords) {
        return () -> {
            if (settlementRecords instanceof SettlementEventLog eventLog) {
                eventLog.close();
            }
        };
    }

    /// The end-of-day settlement's event source.
    ///
    /// @param settlementRecords the settlement records
    /// @param eodWatermark the settlement cuts
    /// @param tradingCalendar the venue's trading calendar
    /// @param tradingSessions the venue's zone
    /// @param venueClock the venue clock
    /// @return the event source
    @Bean
    public EodEventSource eodEventSource(final SettlementRecords settlementRecords,
            final EodWatermark eodWatermark, final TradingCalendar tradingCalendar,
            final TradingSessions tradingSessions, final VenueClock venueClock) {
        return newEventSource(settlementRecords, eodWatermark, tradingCalendar, tradingSessions, venueClock);
    }

    /// Creates the EOD processor that drives settlement file generation.
    ///
    /// @param eodEventSource event source
    /// @param eodWatermark the settlement cuts
    /// @param settlementPositionAccumulator position accumulator
    /// @param settlementFormat output format
    /// @param eod end-of-day properties
    /// @param eodMetrics metrics collector
    /// @param businessCalendar the calendar settlement dates are counted on
    /// @param instruments the instruments: their symbols and settlement lags
    /// @param settlementRecords the settlement records (T-0271: released after each run)
    /// @param rfqSettlement the RFQ trades' settlement source (T-0307)
    /// @param tradingCalendar the venue's trading calendar (the RFQ source's dates)
    /// @param tradingSessions the venue's zone
    /// @param venueClock the venue clock
    /// @return EOD processor
    @Bean
    public EodProcessor eodProcessor(
            final EodEventSource eodEventSource,
            final EodWatermark eodWatermark,
            final SettlementPositionAccumulator settlementPositionAccumulator,
            final SettlementFormat settlementFormat,
            final EodProperties eod,
            final EodMetrics eodMetrics,
            final BusinessCalendar businessCalendar,
            final InstrumentsProperties instruments,
            final SettlementRecords settlementRecords,
            final RfqSettlementSource rfqSettlement,
            final TradingCalendar tradingCalendar,
            final TradingSessions tradingSessions,
            final VenueClock venueClock) {
        Path outputDir = resolveOutputDir(eod);
        Map<Integer, Integer> lagDays = settlementLagDays(instruments);
        Map<Integer, String> symbols = symbols(instruments);
        Set<Integer> continuous = SettlementModes.continuousInstruments(eod.settlementMode(), instruments);
        EodProcessor processor = new EodProcessor(
                eodEventSource,
                eodWatermark,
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
        processor.onRelease(position -> release(settlementRecords, position), maxContinuousLag(lagDays, continuous));
        // T-0307 (ADR 049): the RFQ trades, in the same files, to their own cuts.
        SettlementRecords rfqRecords = rfqSettlement.records();
        EodWatermark rfqCuts = rfqSettlement.watermark();
        if (rfqRecords != null && rfqCuts != null) {
            int source = processor.addSource(
                    newEventSource(rfqRecords, rfqCuts, tradingCalendar, tradingSessions, venueClock), rfqCuts);
            processor.onRelease(source, position -> release(rfqRecords, position));
        }
        return processor;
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
        }
    }

    /// The settlement of a business date for the end-of-day run (T-0247): up to the date's
    /// `EOD_CUT` marker, found among the settlement records ([SettlementCuts]). With the matching
    /// cluster (`market.transport.matching-channel.type=CLUSTER`) each of its shards emits a marker.
    ///
    /// @param eodProcessor EOD processor
    /// @param settlementRecords the settlement records
    /// @param environment the matching channel's type and shards
    /// @param rfqSettlement the RFQ trades' settlement source (T-0307)
    /// @param testReset the test reset, where it is enabled (T-0523: it forgets the cuts read)
    /// @return EOD controller
    @Bean
    public EodController eodController(
            final EodProcessor eodProcessor,
            final SettlementRecords settlementRecords,
            final Environment environment,
            final RfqSettlementSource rfqSettlement,
            final ObjectProvider<TestResetService> testReset) {
        SettlementCuts cuts = new SettlementCuts(settlementRecords, matchingShards(environment), CUT_TIMEOUT);
        EodController controller = new EodController(cuts, eodProcessor);
        // T-0523: the cuts read are forgotten with the records, at the test reset
        testReset.ifAvailable(reset -> reset.addSettlementReset(cuts::reset));
        // T-0307: the RFQ engine's marker too (one), in its own records.
        SettlementRecords rfqRecords = rfqSettlement.records();
        if (rfqRecords != null && eodProcessor.sourceCount() > 1) {
            SettlementCuts rfqCuts = new SettlementCuts(rfqRecords, 1, CUT_TIMEOUT);
            controller.addSourceCuts(1, rfqCuts);
            testReset.ifAvailable(reset -> reset.addSettlementReset(rfqCuts::reset));
        }
        return controller;
    }

    /// T-0247: the matching shards that each emit an `EOD_CUT` marker: the cluster's shards with the
    /// matching cluster (`market.transport.matching-channel.type=CLUSTER`), else one.
    ///
    /// @param environment the settings
    /// @return the number of shards
    static int matchingShards(final Environment environment) {
        return "CLUSTER".equalsIgnoreCase(environment.getProperty("market.transport.matching-channel.type", ""))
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

    /// A source whose fills are dated by the cuts: a fill after the last cut belongs to the open
    /// business date, which is today, or the trading day after the last date settled if that is
    /// later (trading that follows an early end of day).
    private static SettlementEventSource newEventSource(final SettlementRecords records,
            final EodWatermark watermark, final TradingCalendar calendar, final TradingSessions sessions,
            final VenueClock venueClock) {
        return new SettlementEventSource(records, () -> {
            NavigableMap<LocalDate, Long> cuts = watermark.committed();
            LocalDate open = venueClock.instant().atZone(sessions.zone()).toLocalDate();
            if (!cuts.isEmpty() && !cuts.lastKey().isBefore(open)) {
                open = calendar.nextTradingDay(cuts.lastKey());
            }
            return TradeDates.of(cuts, open);
        });
    }

    /// For the reset between system tests: every cut is forgotten, and the events held now,
    /// which belong to the tests before, are no longer read.
    private static void startAfresh(final SettlementRecords records, final EodWatermark watermark) {
        if (watermark instanceof InMemoryEodWatermark inMemory) {
            inMemory.clear();
        } else if (watermark instanceof FileEodWatermark files) {
            files.clear();
        }
        records.reset();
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
