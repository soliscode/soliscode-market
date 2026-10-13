package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.BustEventListener;
import com.soliscode.market.api.EodEventSource;
import com.soliscode.market.api.InjectionResult;
import com.soliscode.market.api.SequencerInjectionPort;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig;
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.ContinuousSettlementJob;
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
import com.soliscode.market.session.OrderContextStore;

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

    private static final Logger log = LoggerFactory.getLogger(EodConfiguration.class);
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
            log.info("Settlement reads the matching event log in {}", eventLog);
        } else {
            InProcessSettlementCapture capture = new InProcessSettlementCapture(orderContextStore);
            poller.ifAvailable(p -> p.setExecutionListener(capture));
            records = capture;
            log.info("Settlement reads the matching event stream, kept in memory (no persistence)");
        }
        testReset.ifAvailable(reset -> reset.setSettlementReset(() -> startAfresh(records, eodWatermark)));
        return records;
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

    /// In Topology A, the sequencer injection port delegates to the EmbeddedSequencer.
    /// The embedded sequencer does not write a durable log, so EOD_CUT is a no-op in A.
    ///
    /// @return no-op sequencer injection port
    @Bean
    public SequencerInjectionPort sequencerInjectionPort() {
        return frame -> new InjectionResult(0L, InjectionResult.STATUS_OK);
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
            final InstrumentsProperties instruments) {
        Path outputDir = resolveOutputDir(eod);
        Map<Integer, Integer> lagDays = settlementLagDays(instruments);
        Map<Integer, String> symbols = symbols(instruments);
        return new EodProcessor(
                eodEventSource,
                eodWatermark,
                settlementPositionAccumulator,
                settlementFormat,
                outputDir,
                eodMetrics,
                businessCalendar,
                instrumentId -> lagDays.getOrDefault(instrumentId, InstrumentConfig.DEFAULT_SETTLEMENT_LAG_DAYS),
                instrumentId -> symbols.getOrDefault(instrumentId, ""),
                SHARD);
    }

    /// Creates the continuous settlement job (Rule EOD-12), where
    /// `market.eod.continuous-settlement-enabled` is `true`. It has its own event source and
    /// accumulator: it runs on the scheduler's thread, beside the end-of-day settlement.
    ///
    /// @param settlementRecords the settlement records
    /// @param eodWatermark the settlement cuts
    /// @param tradingCalendar the venue's trading calendar
    /// @param tradingSessions the venue's zone
    /// @param venueClock the venue clock
    /// @param settlementFormat output format
    /// @param businessCalendar business calendar
    /// @param eod end-of-day properties
    /// @param eodMetrics metrics collector
    /// @param instruments the instruments: their symbols and settlement lags
    /// @return continuous settlement job
    @Bean
    @ConditionalOnProperty(name = "market.eod.continuous-settlement-enabled", havingValue = "true")
    public ContinuousSettlementJob continuousSettlementJob(
            final SettlementRecords settlementRecords,
            final EodWatermark eodWatermark,
            final TradingCalendar tradingCalendar,
            final TradingSessions tradingSessions,
            final VenueClock venueClock,
            final SettlementFormat settlementFormat,
            final BusinessCalendar businessCalendar,
            final EodProperties eod,
            final EodMetrics eodMetrics,
            final InstrumentsProperties instruments) {
        Path outputDir = resolveOutputDir(eod);
        Map<Integer, String> symbols = symbols(instruments);
        return new ContinuousSettlementJob(
                newEventSource(settlementRecords, eodWatermark, tradingCalendar, tradingSessions, venueClock),
                new SettlementPositionAccumulator(),
                settlementFormat,
                businessCalendar,
                outputDir,
                settlementLagDays(instruments),
                eodMetrics,
                instrumentId -> symbols.getOrDefault(instrumentId, ""));
    }

    /// Creates the EOD controller that triggers day-reset processing.
    ///
    /// @param sequencerInjectionPort sequencer injection port
    /// @param eodProcessor EOD processor
    /// @param eodEventSource event source
    /// @param eodResetScheduler EOD reset scheduler for next-day init callback
    /// @param eod end-of-day properties
    /// @return EOD controller
    @Bean
    public EodController eodController(
            final SequencerInjectionPort sequencerInjectionPort,
            final EodProcessor eodProcessor,
            final EodEventSource eodEventSource,
            final EodResetScheduler eodResetScheduler,
            final EodProperties eod) {
        Path outputDir = resolveOutputDir(eod);
        EodController.EodControllerConfig config = new EodController.EodControllerConfig(
                EodController.EodControllerConfig.TriggerMode.SCHEDULED_CLOSE,
                "17:00",    // default admin-cut time
                0,          // shardId 0
                outputDir);
        return new EodController(sequencerInjectionPort, eodProcessor, eodEventSource, config,
                eodResetScheduler::runEndOfDayReset);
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

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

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
    private static @Nullable Path eventLogDirectory(final @Nullable PersistenceProperties persistence) {
        if (persistence == null || !persistence.enabled() || persistence.eventLogPath() == null
                || persistence.eventLogPath().isBlank()) {
            return null;
        }
        return Path.of(persistence.eventLogPath());
    }

    private static Map<Integer, Integer> settlementLagDays(final InstrumentsProperties instruments) {
        Map<Integer, Integer> lagDays = new HashMap<>();
        if (instruments.instruments() != null) {
            for (InstrumentConfig instrument : instruments.instruments()) {
                lagDays.put(instrument.id(), instrument.settlementLagDays());
            }
        }
        return lagDays;
    }

    private static Map<Integer, String> symbols(final InstrumentsProperties instruments) {
        Map<Integer, String> symbols = new HashMap<>();
        if (instruments.instruments() != null) {
            for (InstrumentConfig instrument : instruments.instruments()) {
                symbols.put(instrument.id(), instrument.symbol());
            }
        }
        return symbols;
    }

    private Path resolveOutputDir(final EodProperties eod) {
        if (eod.outputDir() != null) {
            return Path.of(eod.outputDir());
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "market-eod");
    }
}
