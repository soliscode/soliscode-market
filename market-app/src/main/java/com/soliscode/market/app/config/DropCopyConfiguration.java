package com.soliscode.market.app.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.session.ArtioTradeCaptureReportBuilder;
import com.soliscode.market.session.DropCopyConsumerThread;
import com.soliscode.market.session.DropCopyDispatcher;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.TradePairingCoordinator;
import com.soliscode.market.session.TradeReportIdGenerator;

/// Wires the drop copy broadcast layer beans.
///
/// Active only when `market.drop-copy.enabled=true`.
///
/// T-0129 slice 4c2g — drop-copy delivery flipped from QFJ
/// `Session.sendToTarget` to Artio `Session.trySend`. The pairing
/// coordinator now hands off immutable [com.soliscode.market.session
/// .DropCopyTradeRecord] instances to the dispatcher; the consumer
/// thread builds an Artio `TradeCaptureReportEncoder` per record and
/// sends via the live Artio Session.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.drop-copy.enabled", havingValue = "true")
public class DropCopyConfiguration {

    /// Creates drop copy configuration.
    public DropCopyConfiguration() {}

    /// Creates the trade report ID generator.
    ///
    /// @return the trade report ID generator
    @Bean
    public TradeReportIdGenerator tradeReportIdGenerator() {
        return new TradeReportIdGenerator(1L);
    }

    /// Creates the Artio-side trade capture report builder used by the
    /// drop copy consumer thread.
    ///
    /// @param tradeReportIdGenerator generator for unique trade report IDs
    /// @param instrumentService      Feature 041: the instruments' reference data
    /// @param tradingSessions        T-0291: the instruments' trading dates, for `TradeDate (75)`
    /// @return the trade capture report builder
    @Bean
    public ArtioTradeCaptureReportBuilder artioTradeCaptureReportBuilder(
            final TradeReportIdGenerator tradeReportIdGenerator, final InstrumentService instrumentService,
            final ObjectProvider<TradingSessions> tradingSessions) {
        ArtioTradeCaptureReportBuilder builder = new ArtioTradeCaptureReportBuilder(tradeReportIdGenerator,
                instrumentService);
        builder.setTradingDates(tradingSessions.getIfAvailable());
        return builder;
    }

    /// Creates the drop copy event dispatcher.
    ///
    /// @param dropCopy drop-copy configuration (queue sizing)
    /// @return the drop copy dispatcher
    @Bean
    public DropCopyDispatcher dropCopyDispatcher(final DropCopyProperties dropCopy) {
        int queueCapacity = dropCopy.queueSize() > 0
                ? dropCopy.queueSize()
                : 4096;
        return new DropCopyDispatcher(queueCapacity);
    }

    /// Creates the trade pairing coordinator for drop copy delivery.
    ///
    /// @param orderContextStore  store resolving order context for paired trades
    /// @param dropCopyDispatcher dispatcher the coordinator publishes to
    /// @return the trade pairing coordinator
    @Bean
    public TradePairingCoordinator tradePairingCoordinator(
            final OrderContextStore orderContextStore,
            final DropCopyDispatcher dropCopyDispatcher) {
        return new TradePairingCoordinator(orderContextStore, dropCopyDispatcher);
    }

    /// Single daemon thread that drains all drop-copy session MPSC queues and
    /// delivers TradeCaptureReports via Artio `Session.trySend`.
    ///
    /// @param dispatcher the dispatcher whose queues are drained
    /// @param builder    builder that formats trade capture reports
    /// @return the drop copy consumer thread
    @Bean(initMethod = "start", destroyMethod = "stop")
    public DropCopyConsumerThread dropCopyConsumerThread(
            final DropCopyDispatcher dispatcher,
            final ArtioTradeCaptureReportBuilder builder) {
        return new DropCopyConsumerThread(dispatcher, builder);
    }
}
