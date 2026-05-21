package com.soliscode.market.app.config;

import java.util.List;
import java.util.Objects;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.session.DropCopyConsumerThread;
import com.soliscode.market.session.DropCopyDispatcher;
import com.soliscode.market.session.DropCopyFIXAcceptor;
import com.soliscode.market.session.MarketAcceptor;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.TradeCaptureReportBuilder;
import com.soliscode.market.session.TradePairingCoordinator;
import com.soliscode.market.session.TradeReportIdGenerator;

/// Wires the drop copy broadcast layer beans.
///
/// Active only when `market.drop-copy.enabled=true`.
///
/// Phase E of `docs/implementation-gap-plan.md` added the
/// `DropCopyConsumerThread` and `DropCopyFIXAcceptor` beans
/// that were previously missing.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.drop-copy.enabled", havingValue = "true")
public class DropCopyConfiguration {

    /// Creates drop copy configuration.
    public DropCopyConfiguration() {}

    /// Creates the trade report ID generator.
    ///
    /// @return trade report ID generator
    @Bean
    public TradeReportIdGenerator tradeReportIdGenerator() {
        return new TradeReportIdGenerator(1L);
    }

    /// Creates the trade capture report builder.
    ///
    /// @param tradeReportIdGenerator report ID generator
    /// @return trade capture report builder
    @Bean
    public TradeCaptureReportBuilder tradeCaptureReportBuilder(
            final TradeReportIdGenerator tradeReportIdGenerator) {
        return new TradeCaptureReportBuilder(tradeReportIdGenerator);
    }

    /// Creates the drop copy event dispatcher.
    ///
    /// @param props market properties
    /// @return drop copy dispatcher
    @Bean
    public DropCopyDispatcher dropCopyDispatcher(final MarketProperties props) {
        int queueCapacity = props.dropCopy() != null && props.dropCopy().queueSize() > 0
                ? props.dropCopy().queueSize()
                : 4096;
        return new DropCopyDispatcher(queueCapacity);
    }

    /// Creates the trade pairing coordinator for drop copy delivery.
    ///
    /// @param orderContextStore order context store
    /// @param tradeCaptureReportBuilder report builder
    /// @param dropCopyDispatcher drop copy dispatcher
    /// @return trade pairing coordinator
    @Bean
    public TradePairingCoordinator tradePairingCoordinator(
            final OrderContextStore orderContextStore,
            final TradeCaptureReportBuilder tradeCaptureReportBuilder,
            final DropCopyDispatcher dropCopyDispatcher) {
        return new TradePairingCoordinator(
                orderContextStore, tradeCaptureReportBuilder, dropCopyDispatcher);
    }

    /// Single daemon thread that drains all drop-copy session MPSC queues and
    /// delivers TradeCaptureReports via QFJ `Session.sendToTarget`.
    ///
    /// @param dispatcher drop copy dispatcher
    /// @return consumer thread
    @Bean(initMethod = "start", destroyMethod = "stop")
    public DropCopyConsumerThread dropCopyConsumerThread(final DropCopyDispatcher dispatcher) {
        return new DropCopyConsumerThread(dispatcher);
    }

    /// Dedicated FIX acceptor for drop-copy sessions (port C). Filters the
    /// session list for entries with `session-type: DROP_COPY` and
    /// registers them on a separate QFJ acceptor.
    ///
    /// @param marketAcceptor main market acceptor
    /// @param properties market properties
    /// @return drop copy FIX acceptor
    @Bean(initMethod = "start", destroyMethod = "stop")
    public DropCopyFIXAcceptor dropCopyFIXAcceptor(
            final MarketAcceptor marketAcceptor,
            final MarketProperties properties,
            final MembershipService membershipService) {
        List<DropCopyFIXAcceptor.SessionConfig> dcSessions =
                properties.allSessions().stream()
                        .filter(s -> "DROP_COPY".equalsIgnoreCase(s.sessionType()))
                        .map(s -> new DropCopyFIXAcceptor.SessionConfig(
                                Objects.requireNonNull(s.senderCompId()),
                                s.targetCompId(),
                                s.heartbeatInterval()))
                        .toList();
        int port = properties.dropCopy() != null ? properties.dropCopy().port() : 0;
        String storePath = properties.dropCopy() != null
                ? properties.dropCopy().storePath() : null;
        return new DropCopyFIXAcceptor(
                marketAcceptor, port, dcSessions, storePath, membershipService);
    }
}
