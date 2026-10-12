package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Collections;

import org.jspecify.annotations.Nullable;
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
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.ContinuousSettlementJob;
import com.soliscode.market.eod.CsvSettlementFormat;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.eod.EodMetrics;
import com.soliscode.market.eod.EodProcessor;
import com.soliscode.market.eod.InMemoryEodWatermark;
import com.soliscode.market.eod.SettlementFormat;
import com.soliscode.market.eod.SettlementPositionAccumulator;
import com.soliscode.market.matching.AdminCommandProcessor;

/// Wires the EOD settlement and day-reset pipeline.
///
/// Active only when `market.eod.output-dir` is set.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.eod.output-dir")
public class EodConfiguration {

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

    /// Creates the in-memory EOD watermark tracker.
    ///
    /// @return EOD watermark
    @Bean
    public InMemoryEodWatermark eodWatermark() {
        return new InMemoryEodWatermark();
    }

    /// In Topology A, the EOD event source reads directly from the in-process event log.
    /// Provides a no-op implementation until the ChronicleQueue-backed source is wired.
    ///
    /// @return no-op EOD event source
    @Bean
    public EodEventSource eodEventSource() {
        return new EodEventSource() {
            @Override public void seekTo(final long position) {}
            @Override public boolean hasNext(final long maxSeqNo) { return false; }
            @Override public @Nullable Object next() { return null; }
            @Override public long currentPosition() { return 0L; }
            @Override public void close() {}
        };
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
    /// @param eodWatermark watermark tracker
    /// @param settlementPositionAccumulator position accumulator
    /// @param settlementFormat output format
    /// @param eod end-of-day properties
    /// @param eodMetrics metrics collector
    /// @return EOD processor
    @Bean
    public EodProcessor eodProcessor(
            final EodEventSource eodEventSource,
            final InMemoryEodWatermark eodWatermark,
            final SettlementPositionAccumulator settlementPositionAccumulator,
            final SettlementFormat settlementFormat,
            final EodProperties eod,
            final EodMetrics eodMetrics) {
        Path outputDir = resolveOutputDir(eod);
        return new EodProcessor(
                eodEventSource,
                eodWatermark,
                settlementPositionAccumulator,
                settlementFormat,
                outputDir,
                eodMetrics);
    }

    /// Creates the continuous settlement job for intraday settlement.
    ///
    /// @param eodEventSource event source
    /// @param settlementPositionAccumulator position accumulator
    /// @param settlementFormat output format
    /// @param businessCalendar business calendar
    /// @param eod end-of-day properties
    /// @param eodMetrics metrics collector
    /// @return continuous settlement job
    @Bean
    public ContinuousSettlementJob continuousSettlementJob(
            final EodEventSource eodEventSource,
            final SettlementPositionAccumulator settlementPositionAccumulator,
            final SettlementFormat settlementFormat,
            final BusinessCalendar businessCalendar,
            final EodProperties eod,
            final EodMetrics eodMetrics) {
        Path outputDir = resolveOutputDir(eod);
        return new ContinuousSettlementJob(
                eodEventSource,
                settlementPositionAccumulator,
                settlementFormat,
                businessCalendar,
                outputDir,
                Collections.emptyMap(), // instrument settlement lag days — 0 = T+0
                eodMetrics);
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

    private Path resolveOutputDir(final EodProperties eod) {
        if (eod.outputDir() != null) {
            return Path.of(eod.outputDir());
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "market-eod");
    }
}
